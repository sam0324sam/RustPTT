//! Unified native RX voice engine: manages per-session JitterBuffer + OpusDecoder +
//! fade-in/out + multi-speaker mixing completely in Rust.

use std::collections::{HashMap, HashSet, VecDeque};
use std::time::Instant;

use crate::{
    JITTER_BUFFER_GET_AVAILABLE_COUNT, JITTER_BUFFER_OK, JITTER_BUFFER_SET_MARGIN, JitterBuffer,
    OpusDecoder, RNNOISE_FRAME_SIZE, RnnoiseDenoiser, mix_float_to_short, packet_get_nb_frames,
    packet_get_samples_per_frame, parse_mumble_varint,
    tx_dsp::{BiquadFilter, VoiceAgcLimiter, is_pure_tone_frame},
};

const SAMPLE_RATE: i32 = 48_000;
const FRAME_SIZE: usize = 480;
const MAX_OPUS_DECODE_SAMPLES: usize = FRAME_SIZE * 12; // 5760 (120 ms max Opus packet)
const MIN_JITTER_MARGIN_FRAMES: i32 = 2; // 20 ms ultra-low baseline jitter margin
const MAX_JITTER_MARGIN_FRAMES: i32 = 10; // 100 ms adaptive cap on noisy networks
const CLEAN_STREAK_TO_RELAX_MARGIN: u32 = 50; // 500 ms clean reception before stepping down
const MAX_SESSIONS: usize = 64;
const MAX_CONSEC_MISS: i32 = 60; // 600 ms mobile/Wi-Fi jitter tolerance before timeout PASSIVE
const LATE_PACKET_SUPPRESS_MS: u128 = 300; // Ignore out-of-order tail packets after terminator

const TONE_START_LOW_HZ: f32 = 900.0;
const TONE_START_LOW_MS: usize = 50;
const TONE_START_HIGH_HZ: f32 = 1200.0;
const TONE_START_HIGH_MS: usize = 50;
const TONE_START_AMP: f32 = 0.11;
const TONE_END_HZ: f32 = 650.0;
const TONE_END_MS: usize = 45;
const TONE_END_AMP: f32 = 0.12;
const TONE_END_PRE_GAP_MS: usize = 20; // Keep roger beep off the speaker's last voice frame
const TONE_DRAIN_TAIL_MS: usize = 100; // Drain 80 ms AudioTrack/AAudio FIFO before stop()
const RX_TONE_RAMP_SAMPLES: usize = 240; // 5 ms raised-cosine fade in/out at 48 kHz
const MAX_QUEUED_TONES: usize = 8;

struct ToneSegment {
    freq_hz: f32,
    amp: f32,
    total_samples: usize,
    pos_samples: usize,
}

impl ToneSegment {
    fn new(freq_hz: f32, duration_ms: usize, amp: f32) -> Self {
        Self {
            freq_hz,
            amp,
            total_samples: (SAMPLE_RATE as usize * duration_ms) / 1000,
            pos_samples: 0,
        }
    }

    fn silence(duration_ms: usize) -> Self {
        Self {
            freq_hz: 0.0,
            amp: 0.0,
            total_samples: (SAMPLE_RATE as usize * duration_ms) / 1000,
            pos_samples: 0,
        }
    }

    #[inline]
    fn is_silence(&self) -> bool {
        self.amp == 0.0 || self.freq_hz <= 0.0
    }

    #[inline]
    fn next_sample(&mut self) -> f32 {
        let n = self.pos_samples;
        if n >= self.total_samples {
            return 0.0;
        }
        self.pos_samples += 1;
        if self.is_silence() {
            return 0.0;
        }
        let ramp = RX_TONE_RAMP_SAMPLES.min(self.total_samples / 2).max(1);
        let env = if n < ramp {
            0.5 * (1.0 - (std::f32::consts::PI * n as f32 / ramp as f32).cos())
        } else if n >= self.total_samples - ramp {
            let rem = self.total_samples - 1 - n;
            0.5 * (1.0 - (std::f32::consts::PI * rem as f32 / ramp as f32).cos())
        } else {
            1.0
        };
        let phase = 2.0 * std::f32::consts::PI * self.freq_hz * (n as f32) / (SAMPLE_RATE as f32);
        phase.sin() * self.amp * env
    }

    #[inline]
    fn is_finished(&self) -> bool {
        self.pos_samples >= self.total_samples
    }
}

/// Synthesizes clean 48 kHz TX/RX start (900->1200 Hz dual-tone) and end (650 Hz roger beep)
/// signaling tones directly into the post-DSP PCM output stream, with silence pre-gap and
/// hardware FIFO drain tail so AudioTrack/AAudio never truncate the beep.
struct RxToneGenerator {
    enabled: bool,
    queue: VecDeque<ToneSegment>,
}

impl RxToneGenerator {
    fn new() -> Self {
        Self {
            enabled: true,
            queue: VecDeque::with_capacity(MAX_QUEUED_TONES),
        }
    }

    fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled;
        if !enabled {
            self.queue.clear();
        }
    }

    fn strip_trailing_silence(&mut self) {
        while let Some(back) = self.queue.back() {
            if back.is_silence() {
                self.queue.pop_back();
            } else {
                break;
            }
        }
    }

    fn enqueue_start_rx(&mut self) {
        if !self.enabled {
            return;
        }
        self.strip_trailing_silence();
        if self.queue.len() + 3 > MAX_QUEUED_TONES {
            return;
        }
        self.queue.push_back(ToneSegment::new(
            TONE_START_LOW_HZ,
            TONE_START_LOW_MS,
            TONE_START_AMP,
        ));
        self.queue.push_back(ToneSegment::new(
            TONE_START_HIGH_HZ,
            TONE_START_HIGH_MS,
            TONE_START_AMP,
        ));
        self.queue.push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_end_rx(&mut self) {
        if !self.enabled {
            return;
        }
        self.strip_trailing_silence();
        if self.queue.len() + 3 > MAX_QUEUED_TONES {
            return;
        }
        self.queue.push_back(ToneSegment::silence(TONE_END_PRE_GAP_MS));
        self.queue.push_back(ToneSegment::new(
            TONE_END_HZ,
            TONE_END_MS,
            TONE_END_AMP,
        ));
        self.queue.push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_start_local(&mut self) {
        self.queue.clear();
        self.queue.push_back(ToneSegment::new(
            TONE_START_LOW_HZ,
            TONE_START_LOW_MS,
            TONE_START_AMP,
        ));
        self.queue.push_back(ToneSegment::new(
            TONE_START_HIGH_HZ,
            TONE_START_HIGH_MS,
            TONE_START_AMP,
        ));
        self.queue.push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_end_local(&mut self) {
        self.queue.clear();
        self.queue.push_back(ToneSegment::new(
            TONE_END_HZ,
            TONE_END_MS,
            TONE_END_AMP,
        ));
        self.queue.push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    #[inline]
    fn has_pending(&self) -> bool {
        !self.queue.is_empty()
    }

    fn clear(&mut self) {
        self.queue.clear();
    }

    fn mix_into(&mut self, out_pcm: &mut [i16]) {
        if self.queue.is_empty() {
            return;
        }
        for sample in out_pcm.iter_mut() {
            while let Some(front) = self.queue.front() {
                if front.is_finished() {
                    self.queue.pop_front();
                } else {
                    break;
                }
            }
            let Some(seg) = self.queue.front_mut() else {
                break;
            };
            let tone = seg.next_sample() * f32::from(i16::MAX);
            let mixed = (f32::from(*sample) + tone)
                .clamp(f32::from(i16::MIN), f32::from(i16::MAX))
                .round() as i16;
            *sample = mixed;
        }
        while let Some(front) = self.queue.front() {
            if front.is_finished() {
                self.queue.pop_front();
            } else {
                break;
            }
        }
    }
}

pub const TALK_STATE_TALKING: u8 = 0;
pub const TALK_STATE_SHOUTING: u8 = 1;
pub const TALK_STATE_WHISPERING: u8 = 2;
pub const TALK_STATE_PASSIVE: u8 = 0xFF;

struct RxSession {
    jitter: JitterBuffer,
    decoder: OpusDecoder,
    buffer: Vec<f32>,
    buffer_filled: usize,
    last_consume: usize,
    out_scratch: Vec<f32>,
    get_scratch: [u8; 4096],
    fade_in: [f32; FRAME_SIZE],
    fade_out: [f32; FRAME_SIZE],
    miss_count: i32,
    current_margin_frames: i32,
    clean_frame_streak: u32,
    last_alive: bool,
    uc_flags: u8,
    avg_avail: f32,
    last_reported_talk_state: Option<u8>,
    last_pushed_seq: i32,
}

impl RxSession {
    fn new(requested_samples: usize) -> Result<Self, i32> {
        let mut jitter = JitterBuffer::new(FRAME_SIZE as i32).ok_or(-1)?;
        jitter.ctl_set_int(
            JITTER_BUFFER_SET_MARGIN,
            MIN_JITTER_MARGIN_FRAMES * FRAME_SIZE as i32,
        );
        let decoder = OpusDecoder::new(SAMPLE_RATE, 1)?;

        let mut fade_in = [0.0f32; FRAME_SIZE];
        let mut fade_out = [0.0f32; FRAME_SIZE];
        let mul = std::f32::consts::PI / (2.0 * FRAME_SIZE as f32);
        for i in 0..FRAME_SIZE {
            let s = (i as f32 * mul).sin();
            fade_in[i] = s;
            fade_out[FRAME_SIZE - i - 1] = s;
        }

        Ok(Self {
            jitter,
            decoder,
            buffer: vec![0.0f32; requested_samples.max(MAX_OPUS_DECODE_SAMPLES) * 2],
            buffer_filled: 0,
            last_consume: 0,
            out_scratch: vec![0.0f32; MAX_OPUS_DECODE_SAMPLES],
            get_scratch: [0u8; 4096],
            fade_in,
            fade_out,
            miss_count: 0,
            current_margin_frames: MIN_JITTER_MARGIN_FRAMES,
            clean_frame_streak: 0,
            last_alive: true,
            uc_flags: 0,
            avg_avail: 0.0,
            last_reported_talk_state: None,
            last_pushed_seq: -1,
        })
    }

    fn push_packet(&mut self, flags: u8, seq: i32, payload: &[u8]) {
        if payload.is_empty() || payload.len() > 4096 {
            return;
        }
        let Some((header, hdr_len)) = parse_mumble_varint(payload) else {
            return;
        };
        let audio_len = (header & ((1 << 13) - 1)) as usize;
        let audio_slice = payload.get(hdr_len..hdr_len + audio_len);
        let samples = match audio_slice {
            Some(pkt) if !pkt.is_empty() => {
                let nb_frames = packet_get_nb_frames(pkt);
                let spf = packet_get_samples_per_frame(pkt, SAMPLE_RATE);
                if nb_frames > 0 && spf > 0 {
                    nb_frames.saturating_mul(spf)
                } else {
                    FRAME_SIZE as i32
                }
            }
            _ => FRAME_SIZE as i32,
        };
        let seq_u32 = seq.max(0) as u32;
        if seq > self.last_pushed_seq {
            self.last_pushed_seq = seq;
        }
        let span_u32 = samples.max(FRAME_SIZE as i32) as u32;
        self.jitter.put(
            payload,
            seq_u32.wrapping_mul(FRAME_SIZE as u32),
            span_u32,
            (seq_u32 & 0xFFFF) as u16,
            u32::from(flags),
        );
    }

    /// Produces `requested_samples` of float PCM in `self.buffer[..requested_samples]`.
    /// Returns `(emit_this_tick, new_talk_state_if_changed)`.
    fn step_decode(
        &mut self,
        requested_samples: usize,
        missing_frames_out: &mut u64,
        decode_avg_us: &mut u64,
    ) -> (bool, Option<u8>) {
        if self.buffer_filled > self.last_consume {
            let rem = self.buffer_filled - self.last_consume;
            self.buffer.copy_within(self.last_consume..self.buffer_filled, 0);
            self.buffer_filled = rem;
        } else {
            self.buffer_filled = 0;
        }
        self.last_consume = requested_samples;

        if self.buffer_filled >= requested_samples {
            return (self.last_alive, None);
        }

        let mut next_alive = self.last_alive;
        while self.buffer_filled < requested_samples {
            let mut decoded_samples = FRAME_SIZE;
            if self.buffer.len() < self.buffer_filled + MAX_OPUS_DECODE_SAMPLES {
                self.buffer.resize(self.buffer_filled + MAX_OPUS_DECODE_SAMPLES, 0.0);
            }

            if !self.last_alive {
                self.out_scratch[..FRAME_SIZE].fill(0.0);
            } else {
                let ts = self.jitter.pointer_timestamp();
                let avail_packets = self
                    .jitter
                    .ctl_get_int(JITTER_BUFFER_GET_AVAILABLE_COUNT)
                    .unwrap_or(0)
                    .max(0) as f32;

                if ts == 0 && avail_packets < self.avg_avail.ceil() {
                    self.miss_count += 1;
                    if self.miss_count < 20 {
                        self.buffer[self.buffer_filled..self.buffer_filled + FRAME_SIZE].fill(0.0);
                        self.buffer_filled += FRAME_SIZE;
                        continue;
                    }
                }

                let outcome = self.jitter.get(&mut self.get_scratch, FRAME_SIZE as i32);
                let mut pkt_slice: Option<(usize, usize, bool)> = None;
                let mut use_fec = false;
                if outcome.status == JITTER_BUFFER_OK {
                    let pkt_len = outcome.len as usize;
                    if pkt_len <= self.get_scratch.len() {
                        self.miss_count = 0;
                        self.clean_frame_streak = self.clean_frame_streak.saturating_add(1);
                        if self.clean_frame_streak >= CLEAN_STREAK_TO_RELAX_MARGIN
                            && self.current_margin_frames > MIN_JITTER_MARGIN_FRAMES
                        {
                            self.clean_frame_streak = 0;
                            self.current_margin_frames -= 1;
                            self.jitter.ctl_set_int(
                                JITTER_BUFFER_SET_MARGIN,
                                self.current_margin_frames * FRAME_SIZE as i32,
                            );
                        }
                        self.uc_flags = (outcome.user_data & 0xFF) as u8;
                        if let Some((header, hdr_len)) = parse_mumble_varint(&self.get_scratch[..pkt_len]) {
                            let size = (header & ((1 << 13) - 1)) as usize;
                            let has_term = (header & (1 << 13)) != 0;
                            if hdr_len + size <= pkt_len {
                                pkt_slice = Some((hdr_len, hdr_len + size, has_term));
                            }
                        }
                        if avail_packets >= self.avg_avail {
                            self.avg_avail = avail_packets;
                        } else {
                            self.avg_avail *= 0.99;
                        }
                    }
                } else {
                    self.jitter.update_delay();
                    *missing_frames_out = missing_frames_out.saturating_add(1);
                    self.miss_count += 1;
                    self.clean_frame_streak = 0;
                    if self.current_margin_frames < MAX_JITTER_MARGIN_FRAMES {
                        self.current_margin_frames =
                            (self.current_margin_frames + 2).min(MAX_JITTER_MARGIN_FRAMES);
                        self.jitter.ctl_set_int(
                            JITTER_BUFFER_SET_MARGIN,
                            self.current_margin_frames * FRAME_SIZE as i32,
                        );
                    }
                    if avail_packets >= 1.0 {
                        use_fec = true;
                    }
                    if self.miss_count > MAX_CONSEC_MISS {
                        next_alive = false;
                    }
                }

                let start = Instant::now();
                if let Some((off, end, has_term)) = pkt_slice {
                    let opus_pkt = if off < end { Some(&self.get_scratch[off..end]) } else { None };
                    match self.decoder.decode_float(opus_pkt, &mut self.out_scratch, MAX_OPUS_DECODE_SAMPLES, false) {
                        Ok(n) if n > 0 => decoded_samples = n,
                        _ => {
                            self.out_scratch[..FRAME_SIZE].fill(0.0);
                            decoded_samples = FRAME_SIZE;
                        }
                    }
                    self.jitter.update_delay();
                    if has_term {
                        next_alive = false;
                    }
                } else {
                    match self.decoder.decode_float(None, &mut self.out_scratch, FRAME_SIZE, use_fec) {
                        Ok(n) if n > 0 => decoded_samples = n,
                        _ => {
                            self.out_scratch[..FRAME_SIZE].fill(0.0);
                            decoded_samples = FRAME_SIZE;
                        }
                    }
                }
                let elapsed_us = start.elapsed().as_micros() as u64;
                *decode_avg_us = if *decode_avg_us == 0 {
                    elapsed_us
                } else {
                    (*decode_avg_us * 7 + elapsed_us) / 8
                };

                if !next_alive {
                    for (s, &f) in self.out_scratch[..FRAME_SIZE].iter_mut().zip(self.fade_out.iter()) {
                        *s *= f;
                    }
                } else if ts == 0 {
                    for (s, &f) in self.out_scratch[..FRAME_SIZE].iter_mut().zip(self.fade_in.iter()) {
                        *s *= f;
                    }
                }

                let ticks = (decoded_samples / FRAME_SIZE).max(1);
                for _ in 0..ticks {
                    self.jitter.tick();
                }
            }

            self.buffer[self.buffer_filled..self.buffer_filled + decoded_samples]
                .copy_from_slice(&self.out_scratch[..decoded_samples]);
            self.buffer_filled += decoded_samples;
        }

        let talk_state = if !next_alive {
            TALK_STATE_PASSIVE
        } else {
            match self.uc_flags {
                0 => TALK_STATE_TALKING,
                1 => TALK_STATE_SHOUTING,
                _ => TALK_STATE_WHISPERING,
            }
        };
        let changed = if self.last_reported_talk_state != Some(talk_state) {
            self.last_reported_talk_state = Some(talk_state);
            Some(talk_state)
        } else {
            None
        };

        let emit = self.last_alive;
        self.last_alive = next_alive;
        (emit, changed)
    }
}

/// Post-mix RX clarity & noise reduction chain:
/// 100 Hz speaker-protection HPF -> optional 48 kHz RNNoise -> 2.8 kHz presence EQ -> RX AGC/limiter.
struct RxPostProcessor {
    hpf_100hz: BiquadFilter,
    denoiser: RnnoiseDenoiser,
    presence_eq: BiquadFilter,
    agc: VoiceAgcLimiter,
    denoise_enabled: bool,
}

impl RxPostProcessor {
    fn new() -> Self {
        Self {
            hpf_100hz: BiquadFilter::high_pass(SAMPLE_RATE as f32, 100.0),
            denoiser: RnnoiseDenoiser::new(),
            presence_eq: BiquadFilter::peaking_eq(SAMPLE_RATE as f32, 2_800.0, 1.1, 2.0),
            agc: VoiceAgcLimiter::with_target(5_200.0, 0.40, 2.8),
            denoise_enabled: true,
        }
    }

    fn process_in_place(&mut self, pcm: &mut [i16]) {
        if pcm.is_empty() {
            return;
        }
        self.hpf_100hz.process_in_place(pcm);
        let mut vad_prob = 1.0f32;
        let pcm_len = pcm.len();
        if self.denoise_enabled
            && pcm_len.is_multiple_of(RNNOISE_FRAME_SIZE)
            && !is_pure_tone_frame(pcm)
        {
            let mut dry_buf = [0i16; 960];
            let has_dry = pcm_len <= dry_buf.len();
            if has_dry {
                dry_buf[..pcm_len].copy_from_slice(pcm);
            }
            if let Ok(v) = self.denoiser.process_in_place(pcm) {
                vad_prob = v;
                // 65% denoised / 35% dry blend prevents double-RNNoise watery artifacts when
                // receiving audio from teammates already transmitting with RustPTT RNNoise.
                if has_dry {
                    for (wet, &dry) in pcm.iter_mut().zip(dry_buf[..pcm_len].iter()) {
                        let blended = f32::from(*wet) * 0.65 + f32::from(dry) * 0.35;
                        *wet = blended.clamp(f32::from(i16::MIN), f32::from(i16::MAX)).round() as i16;
                    }
                }
            }
        }
        self.presence_eq.process_in_place(pcm);
        self.agc.process_in_place(pcm, vad_prob);
    }
}

/// Manages all active RX speaker jitter buffers, Opus decoders, and mixing in native Rust.
pub struct RxMixerEngine {
    requested_samples: usize,
    sessions: HashMap<i32, RxSession>,
    active_speakers: HashSet<i32>,
    ended_sessions: HashMap<i32, (Instant, i32)>,
    mix_accum: Vec<f32>,
    post_proc: RxPostProcessor,
    tone_gen: RxToneGenerator,
    jitter_missing_frames: u64,
    decode_avg_us: u64,
}

impl RxMixerEngine {
    pub fn new(requested_samples: usize) -> Self {
        let req = requested_samples.max(FRAME_SIZE);
        Self {
            requested_samples: req,
            sessions: HashMap::with_capacity(8),
            active_speakers: HashSet::with_capacity(8),
            ended_sessions: HashMap::with_capacity(8),
            mix_accum: vec![0.0f32; req],
            post_proc: RxPostProcessor::new(),
            tone_gen: RxToneGenerator::new(),
            jitter_missing_frames: 0,
            decode_avg_us: 0,
        }
    }

    pub fn set_rx_denoise_enabled(&mut self, enabled: bool) {
        self.post_proc.denoise_enabled = enabled;
    }

    pub fn set_rx_tones_enabled(&mut self, enabled: bool) {
        self.tone_gen.set_enabled(enabled);
    }

    pub fn play_local_start_tone(&mut self) {
        self.tone_gen.enqueue_start_local();
    }

    pub fn play_local_end_tone(&mut self) {
        self.tone_gen.enqueue_end_local();
    }

    pub fn min_active_margin_frames(&self) -> i32 {
        self.sessions
            .values()
            .map(|s| s.current_margin_frames)
            .min()
            .unwrap_or(MIN_JITTER_MARGIN_FRAMES)
    }

    pub fn push_packet(&mut self, session_id: i32, flags: u8, seq: i32, payload: &[u8]) {
        if !self.sessions.contains_key(&session_id) {
            if let Some(&(ended_at, last_seq)) = self.ended_sessions.get(&session_id) {
                if ended_at.elapsed().as_millis() < LATE_PACKET_SUPPRESS_MS
                    && seq <= last_seq
                    && last_seq.saturating_sub(seq) <= 32
                {
                    return;
                }
                self.ended_sessions.remove(&session_id);
            }
            if self.sessions.len() >= MAX_SESSIONS {
                return;
            }
            if let Ok(sess) = RxSession::new(self.requested_samples) {
                self.sessions.insert(session_id, sess);
            } else {
                return;
            }
        }
        if let Some(sess) = self.sessions.get_mut(&session_id) {
            sess.push_packet(flags, seq, payload);
        }
    }

    /// Decodes active speakers and mixes into `out_pcm` (`len == requested_samples`).
    /// Returns `true` if audio (voice or pending signaling tone) was written, `false` if idle.
    pub fn mix_next_frame(&mut self, out_pcm: &mut [i16], talk_events: &mut Vec<(i32, u8)>) -> bool {
        talk_events.clear();
        if out_pcm.len() < self.requested_samples {
            return false;
        }
        let req = self.requested_samples;
        if self.sessions.is_empty() {
            if self.tone_gen.has_pending() {
                out_pcm[..req].fill(0);
                self.tone_gen.mix_into(&mut out_pcm[..req]);
                return true;
            }
            return false;
        }

        let mut dead_ids: Vec<i32> = Vec::new();
        let mut active_ids: Vec<i32> = Vec::with_capacity(self.sessions.len());

        for (&sid, sess) in self.sessions.iter_mut() {
            let (emit, changed) = sess.step_decode(
                req,
                &mut self.jitter_missing_frames,
                &mut self.decode_avg_us,
            );
            if let Some(st) = changed {
                talk_events.push((sid, st));
                if st == TALK_STATE_PASSIVE {
                    let removed = self.active_speakers.remove(&sid);
                    if removed && self.active_speakers.is_empty() {
                        self.tone_gen.enqueue_end_rx();
                    }
                } else {
                    let was_empty = self.active_speakers.is_empty();
                    self.active_speakers.insert(sid);
                    if was_empty {
                        self.tone_gen.enqueue_start_rx();
                    }
                }
            }
            if emit {
                active_ids.push(sid);
            } else {
                dead_ids.push(sid);
            }
        }

        if active_ids.is_empty() {
            for sid in dead_ids {
                if let Some(sess) = self.sessions.remove(&sid) {
                    self.ended_sessions
                        .insert(sid, (Instant::now(), sess.last_pushed_seq));
                }
            }
            if self.tone_gen.has_pending() {
                out_pcm[..req].fill(0);
                self.tone_gen.mix_into(&mut out_pcm[..req]);
                return true;
            }
            return false;
        }

        if active_ids.len() == 1 {
            let sid = active_ids[0];
            if let Some(sess) = self.sessions.get(&sid) {
                let slice = &sess.buffer[..req];
                mix_float_to_short(&[slice], &mut out_pcm[..req], &mut self.mix_accum);
            }
        } else {
            if self.mix_accum.len() < req {
                self.mix_accum.resize(req, 0.0);
            } else {
                self.mix_accum[..req].fill(0.0);
            }
            for &sid in &active_ids {
                if let Some(sess) = self.sessions.get(&sid) {
                    for (acc, &sample) in self.mix_accum[..req].iter_mut().zip(sess.buffer[..req].iter()) {
                        *acc += sample;
                    }
                }
            }
            for (dst, &sample) in out_pcm[..req].iter_mut().zip(self.mix_accum[..req].iter()) {
                let clamped = sample.clamp(-1.0, 1.0);
                *dst = (clamped * f32::from(i16::MAX)) as i16;
            }
        }

        self.post_proc.process_in_place(&mut out_pcm[..req]);
        // Mix incoming start/end signaling tones AFTER RxPostProcessor so RNNoise/AGC never squash them.
        self.tone_gen.mix_into(&mut out_pcm[..req]);

        for sid in dead_ids {
            if let Some(sess) = self.sessions.remove(&sid) {
                self.ended_sessions
                    .insert(sid, (Instant::now(), sess.last_pushed_seq));
            }
        }
        true
    }

    pub fn active_session_count(&self) -> usize {
        self.sessions.len()
    }

    pub fn jitter_missing_frames(&self) -> u64 {
        self.jitter_missing_frames
    }

    pub fn decode_avg_us(&self) -> u64 {
        self.decode_avg_us
    }

    pub fn clear(&mut self) {
        self.sessions.clear();
        self.active_speakers.clear();
        self.ended_sessions.clear();
        self.tone_gen.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{OPUS_APPLICATION_VOIP, OpusEncoder};

    fn make_mumble_opus_packet(pkt: &[u8], terminator: bool) -> Vec<u8> {
        let mut header = pkt.len() as u64;
        if terminator {
            header |= 1 << 13;
        }
        let mut out = Vec::with_capacity(2 + pkt.len());
        if header < 0x80 {
            out.push(header as u8);
        } else {
            out.push(((header >> 8) as u8 & 0x3F) | 0x80);
            out.push((header & 0xFF) as u8);
        }
        out.extend_from_slice(pkt);
        out
    }

    #[test]
    fn rx_mixer_decodes_and_emits_talk_state_until_terminator() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let pcm_in: Vec<i16> = (0..960)
            .map(|i| ((2.0 * std::f32::consts::PI * 440.0 * (i as f32) / 48_000.0).sin() * 10_000.0) as i16)
            .collect();
        let mut opus_buf = [0u8; 512];
        let len = enc.encode(&pcm_in, 960, &mut opus_buf).unwrap();
        let pkt = make_mumble_opus_packet(&opus_buf[..len], false);
        let term_pkt = make_mumble_opus_packet(&opus_buf[..len], true);

        let mut mixer = RxMixerEngine::new(960);
        mixer.push_packet(7, 0, 0, &pkt);
        mixer.push_packet(7, 0, 2, &term_pkt);

        let mut out = [0i16; 960];
        let mut events = Vec::new();
        assert!(mixer.mix_next_frame(&mut out, &mut events));
        assert!(events.contains(&(7, TALK_STATE_TALKING)));
        assert!(out.iter().any(|&s| s != 0));

        // Second packet carries terminator: emits last voice frame and queues 20ms gap + 45ms roger beep + 100ms drain.
        assert!(mixer.mix_next_frame(&mut out, &mut events));
        assert!(events.contains(&(7, TALK_STATE_PASSIVE)));

        // Drain all queued start/end tones and trailing 100ms FIFO drain silence cleanly.
        let mut drained_chunks = 0;
        let mut saw_nonzero_tone = false;
        while mixer.mix_next_frame(&mut out, &mut events) {
            if out.iter().any(|&s| s != 0) {
                saw_nonzero_tone = true;
            }
            drained_chunks += 1;
            assert!(drained_chunks < 20, "tone queue must terminate cleanly");
        }
        assert_eq!(mixer.active_session_count(), 0);
        assert!(saw_nonzero_tone);
        assert!(drained_chunks >= 5, "must include 100ms drain tail");

        // Late out-of-order UDP packet with seq <= last_pushed_seq (2) must be suppressed cleanly.
        mixer.push_packet(7, 0, 1, &pkt);
        assert_eq!(mixer.active_session_count(), 0);
        assert!(!mixer.mix_next_frame(&mut out, &mut events));
    }

    #[test]
    fn local_tx_tones_play_and_drain_cleanly_when_idle() {
        let mut mixer = RxMixerEngine::new(960);
        let mut out = [0i16; 960];
        let mut events = Vec::new();

        mixer.play_local_start_tone();
        let mut start_chunks = 0;
        let mut nonzero_chunks = 0;
        while mixer.mix_next_frame(&mut out, &mut events) {
            if out.iter().any(|&s| s != 0) {
                nonzero_chunks += 1;
            }
            start_chunks += 1;
            assert!(start_chunks < 20);
        }
        // 100ms dual tone (5 chunks) + 100ms drain tail (5 chunks) = 10 chunks
        assert_eq!(start_chunks, 10);
        assert_eq!(nonzero_chunks, 5);

        mixer.play_local_end_tone();
        let mut end_chunks = 0;
        while mixer.mix_next_frame(&mut out, &mut events) {
            end_chunks += 1;
            assert!(end_chunks < 20);
        }
        // 45ms roger beep + 100ms drain = 145ms -> 8 chunks of 20ms
        assert_eq!(end_chunks, 8);
    }

    #[test]
    fn rx_tone_generator_can_be_disabled() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let pcm_in = [0i16; 960];
        let mut opus_buf = [0u8; 512];
        let len = enc.encode(&pcm_in, 960, &mut opus_buf).unwrap();
        let term_pkt = make_mumble_opus_packet(&opus_buf[..len], true);

        let mut mixer = RxMixerEngine::new(960);
        mixer.set_rx_tones_enabled(false);
        mixer.push_packet(9, 0, 0, &term_pkt);

        let mut out = [0i16; 960];
        let mut events = Vec::new();
        assert!(mixer.mix_next_frame(&mut out, &mut events));
        assert!(events.contains(&(9, TALK_STATE_PASSIVE)));
        // With tones disabled, no trailing roger beep frames are emitted after terminator.
        assert!(!mixer.mix_next_frame(&mut out, &mut events));
    }
}
