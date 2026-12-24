//! Unified native RX voice engine: manages per-session JitterBuffer + OpusDecoder +
//! fade-in/out + multi-speaker mixing completely in Rust.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use rustptt_wire::udp;

use crate::replay::ReplayStore;
use crate::{
    JITTER_BUFFER_GET_AVAILABLE_COUNT, JITTER_BUFFER_MISSING, JITTER_BUFFER_OK,
    JITTER_BUFFER_SET_MARGIN, JitterBuffer, OpusDecoder, packet_get_nb_frames,
    packet_get_samples_per_frame,
    tx_dsp::{BiquadFilter, soft_limit},
};

const SAMPLE_RATE: i32 = 48_000;
const FRAME_SIZE: usize = 480;
const MAX_OPUS_DECODE_SAMPLES: usize = FRAME_SIZE * 12; // 5760 (120 ms max Opus packet)
const MIN_JITTER_MARGIN_FRAMES: i32 = 2; // 20 ms ultra-low baseline jitter margin
const MAX_JITTER_MARGIN_FRAMES: i32 = 10; // 100 ms adaptive cap on noisy networks
const CLEAN_STREAK_TO_RELAX_MARGIN: u32 = 50; // 500 ms clean reception before stepping down
const START_PREBUFFER_PACKETS: f32 = 2.0; // 20 ms packets queued before the first pull of a spurt
const MAX_SESSIONS: usize = 64;
// Decouple silence from hangup: PLC already fades to pure silence after 80 ms (PLC_FADE_END_FRAMES),
// while normal PTT release ends immediately (0 ms) via the Opus terminator packet. Without one, the
// server's floor IDLE ends the spurt (its dead-man frees the floor at most 3 s after the last voice),
// so this 4 s timeout is only a safety net. It must outlast the talker's switch to the TCP tunnel
// when UDP dies mid-spurt (about 2 s of lost voice) and 4G TCP retransmission stalls, or the
// listener hears an end tone and a new start tone while the talker still holds the floor.
const MAX_CONSEC_MISS: i32 = 400;
// If a speaker's session timed out (not a real PTT terminator) and packets resume within 1 s,
// suppress the RX start dual-tone so brief extreme cellular dropouts never chirp mid-sentence.
const START_TONE_TIMEOUT_COOLDOWN_MS: u128 = 1_000;
// WebRTC NetEQ-style concealment discipline (10 ms frames):
const PLC_FULL_FRAMES: i32 = 4; // misses 1..=4 (0-40 ms): plain Opus PLC
const PLC_FADE_END_FRAMES: i32 = 8; // misses 5..=8 (40-80 ms): PLC linearly faded to 0; then silence
const TAIL_DECLICK_SAMPLES: usize = 48; // 1 ms ramp from the last emitted sample to 0 on hard stops
// Ignore duplicated / out-of-order tail packets that trail a finished talk spurt (covers 4G TCP
// head-of-line blocking where the tail can arrive several hundred ms late).
const LATE_PACKET_SUPPRESS_MS: u128 = 1_000;
// Floor control: after the server's IDLE for a session that is still playing, end its spurt once
// the jitter buffer has drained AND no packet from it has arrived for this long, instead of
// waiting for MAX_CONSEC_MISS (4 s). Queued voice always plays out first (Speex may have grown
// its delay on 4G or TCP), and IDLE over TCP may overtake the last UDP packets.
const IDLE_END_NO_PACKET_MS: u128 = 200;
// After an IDLE end, packets of that session up to this many frames past its last sequence
// number are its late tail (dropped silently for LATE_PACKET_SUPPRESS_MS), not a new spurt.
const IDLE_LATE_TAIL_FRAMES: i32 = 50;

const TONE_START_LOW_HZ: f32 = 900.0;
const TONE_START_LOW_MS: usize = 50;
const TONE_START_HIGH_HZ: f32 = 1200.0;
const TONE_START_HIGH_MS: usize = 50;
const TONE_START_AMP: f32 = 0.11;
// Local PTT permit tone: same rising 900 -> 1200 Hz pair as the RX start tone, but short, because
// TX opens only once it has left the speaker and people start talking as the beep starts.
const TONE_PERMIT_LOW_MS: usize = 25;
const TONE_PERMIT_HIGH_MS: usize = 25;
/// Length of the local permit tone. Java's `RxEngineNative.PERMIT_TONE_DURATION_MS` must match
/// (checked by `mumla-native`'s `java_abi` test).
pub const PERMIT_TONE_DURATION_MS: usize = TONE_PERMIT_LOW_MS + TONE_PERMIT_HIGH_MS;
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
    /// Last audible segment of the local PTT permit tone: finishing it raises
    /// [`TALK_EVENT_PERMIT_TONE_END`].
    ends_permit_tone: bool,
}

impl ToneSegment {
    fn new(freq_hz: f32, duration_ms: usize, amp: f32) -> Self {
        Self {
            freq_hz,
            amp,
            total_samples: (SAMPLE_RATE as usize * duration_ms) / 1000,
            pos_samples: 0,
            ends_permit_tone: false,
        }
    }

    fn ending_permit_tone(mut self) -> Self {
        self.ends_permit_tone = true;
        self
    }

    fn silence(duration_ms: usize) -> Self {
        Self {
            freq_hz: 0.0,
            amp: 0.0,
            total_samples: (SAMPLE_RATE as usize * duration_ms) / 1000,
            pos_samples: 0,
            ends_permit_tone: false,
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
    #[cfg(test)]
    end_rx_enqueued: u32,
    #[cfg(test)]
    start_rx_enqueued: u32,
    enabled: bool,
    queue: VecDeque<ToneSegment>,
    /// Samples into the last mixed chunk at which the permit tone's final sample was mixed.
    permit_tone_end_offset: Option<usize>,
}

impl RxToneGenerator {
    fn new() -> Self {
        Self {
            #[cfg(test)]
            end_rx_enqueued: 0,
            #[cfg(test)]
            start_rx_enqueued: 0,
            enabled: true,
            queue: VecDeque::with_capacity(MAX_QUEUED_TONES),
            permit_tone_end_offset: None,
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
        #[cfg(test)]
        {
            self.start_rx_enqueued += 1;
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
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_end_rx(&mut self) {
        if !self.enabled {
            return;
        }
        self.strip_trailing_silence();
        if self.queue.len() + 3 > MAX_QUEUED_TONES {
            return;
        }
        #[cfg(test)]
        {
            self.end_rx_enqueued += 1;
        }
        self.queue
            .push_back(ToneSegment::silence(TONE_END_PRE_GAP_MS));
        self.queue
            .push_back(ToneSegment::new(TONE_END_HZ, TONE_END_MS, TONE_END_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_start_local(&mut self) {
        self.queue.clear();
        self.queue.push_back(ToneSegment::new(
            TONE_START_LOW_HZ,
            TONE_PERMIT_LOW_MS,
            TONE_START_AMP,
        ));
        self.queue.push_back(
            ToneSegment::new(TONE_START_HIGH_HZ, TONE_PERMIT_HIGH_MS, TONE_START_AMP)
                .ending_permit_tone(),
        );
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_end_local(&mut self) {
        self.queue.clear();
        self.queue
            .push_back(ToneSegment::new(TONE_END_HZ, TONE_END_MS, TONE_END_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_busy_local(&mut self) {
        self.queue.clear();
        self.queue
            .push_back(ToneSegment::new(320.0, 90, TONE_START_AMP));
        self.queue.push_back(ToneSegment::silence(30));
        self.queue
            .push_back(ToneSegment::new(260.0, 120, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    /// Screen/pocket lock: a fast high trill, then a low closing note, so it
    /// cannot be mistaken for any PTT tone.
    fn enqueue_lock_local(&mut self) {
        self.queue.clear();
        for idx in 0..6 {
            let hz = if idx % 2 == 0 { 1400.0 } else { 1000.0 };
            self.queue
                .push_back(ToneSegment::new(hz, 40, TONE_START_AMP));
        }
        self.queue.push_back(ToneSegment::silence(30));
        self.queue
            .push_back(ToneSegment::new(600.0, 120, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    /// Server unreachable: a rising three-note "intercept" sequence, unlike the
    /// low two-note busy tone.
    fn enqueue_server_down_local(&mut self) {
        self.queue.clear();
        self.queue
            .push_back(ToneSegment::new(950.0, 130, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::new(1400.0, 130, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::new(1800.0, 200, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_unlock_ack_local(&mut self) {
        self.queue.clear();
        self.queue
            .push_back(ToneSegment::new(800.0, 60, TONE_START_AMP));
        self.queue.push_back(ToneSegment::silence(25));
        self.queue
            .push_back(ToneSegment::new(1200.0, 90, TONE_START_AMP));
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    fn enqueue_tot_warning_local(&mut self) {
        self.queue.clear();
        for idx in 0..3 {
            self.queue
                .push_back(ToneSegment::new(1000.0, 80, TONE_START_AMP));
            if idx < 2 {
                self.queue.push_back(ToneSegment::silence(40));
            }
        }
        self.queue
            .push_back(ToneSegment::silence(TONE_DRAIN_TAIL_MS));
    }

    #[inline]
    fn has_pending(&self) -> bool {
        !self.queue.is_empty()
    }

    fn clear(&mut self) {
        self.queue.clear();
        self.permit_tone_end_offset = None;
    }

    /// Returns where the permit tone ended in the last mixed chunk, once.
    fn take_permit_tone_end(&mut self) -> Option<usize> {
        self.permit_tone_end_offset.take()
    }

    fn mix_into(&mut self, out_pcm: &mut [i16]) {
        if self.queue.is_empty() {
            return;
        }
        for (idx, sample) in out_pcm.iter_mut().enumerate() {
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
            if seg.ends_permit_tone && seg.is_finished() {
                self.permit_tone_end_offset = Some(idx + 1);
            }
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
/// Not a talk state: a talk event `(offset, TALK_EVENT_PERMIT_TONE_END)` says the local PTT
/// permit tone's last sample is sample `offset - 1` of the chunk just mixed, so the caller can
/// time when the tone leaves the speaker.
pub const TALK_EVENT_PERMIT_TONE_END: u8 = 0xFE;

// Local tone types for `play_local_tone`; Java's `RxEngineNative.RX_LOCAL_TONE_*` must match
// (checked by `mumla-native`'s `java_abi` test).
pub const LOCAL_TONE_STOP: i32 = 0;
pub const LOCAL_TONE_START: i32 = 1;
pub const LOCAL_TONE_END: i32 = 2;
pub const LOCAL_TONE_BUSY: i32 = 3;
pub const LOCAL_TONE_LOCK: i32 = 4;
pub const LOCAL_TONE_UNLOCK_ACK: i32 = 5;
pub const LOCAL_TONE_TOT_WARNING: i32 = 6;
pub const LOCAL_TONE_SERVER_DOWN: i32 = 7;

/// Writes one line to Android logcat (tag `MumlaRxDiag`); no-op on host builds.
fn rx_diag_log(msg: &str) {
    #[cfg(target_os = "android")]
    {
        #[link(name = "log")]
        unsafe extern "C" {
            fn __android_log_write(
                prio: std::ffi::c_int,
                tag: *const std::ffi::c_char,
                text: *const std::ffi::c_char,
            ) -> std::ffi::c_int;
        }
        if let Ok(text) = std::ffi::CString::new(msg) {
            // SAFETY: both pointers are valid NUL-terminated strings for the duration of the call.
            unsafe {
                __android_log_write(4, c"MumlaRxDiag".as_ptr(), text.as_ptr());
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = msg;
    }
}

/// Per-utterance RX diagnostics, summarised once to logcat when the session ends.
#[derive(Default)]
struct RxDiag {
    started_at: Option<Instant>,
    last_arrival: Option<Instant>,
    pkts: u32,
    first_seq: i32,
    /// Sequence number (10 ms frame units) just past the newest packet seen.
    next_expected_seq: i32,
    seq_gap_frames: u32,
    late_or_dup: u32,
    max_gap_ms: u32,
    gaps_over_60ms: u32,
    gaps_over_120ms: u32,
    jb_miss: u32,
    plc_frames: u32,
    silent_conceal_frames: u32,
    max_margin_frames: i32,
    decoded_frames: u32,
}

impl RxDiag {
    fn on_packet(&mut self, seq: i32, frames: i32) {
        let now = Instant::now();
        if self.started_at.is_none() {
            self.started_at = Some(now);
            self.first_seq = seq;
            self.next_expected_seq = seq;
        }
        if let Some(prev) = self.last_arrival {
            let gap = now
                .duration_since(prev)
                .as_millis()
                .min(u128::from(u32::MAX)) as u32;
            self.max_gap_ms = self.max_gap_ms.max(gap);
            if gap > 60 {
                self.gaps_over_60ms += 1;
            }
            if gap > 120 {
                self.gaps_over_120ms += 1;
            }
        }
        self.last_arrival = Some(now);
        self.pkts += 1;
        if seq < self.next_expected_seq {
            self.late_or_dup += 1;
        } else {
            self.seq_gap_frames += (seq - self.next_expected_seq) as u32;
            self.next_expected_seq = seq + frames.max(1);
        }
    }

    fn summary(&self, session_id: i32, end: &str) -> String {
        let dur_ms = self.started_at.map_or(0, |t| t.elapsed().as_millis());
        format!(
            "session={session_id} dur={dur_ms}ms pkts={} seq={}..{} seq_gap_frames={} late_or_dup={} \
             max_gap={}ms gaps>60ms={} gaps>120ms={} jb_miss={} plc={} silent_conceal={} \
             decoded={} max_margin={} end={}",
            self.pkts,
            self.first_seq,
            self.next_expected_seq,
            self.seq_gap_frames,
            self.late_or_dup,
            self.max_gap_ms,
            self.gaps_over_60ms,
            self.gaps_over_120ms,
            self.jb_miss,
            self.plc_frames,
            self.silent_conceal_frames,
            self.decoded_frames,
            self.max_margin_frames,
            end,
        )
    }
}

struct RxSession {
    diag: RxDiag,
    /// A packet carrying the Opus terminator bit has been pushed for this spurt.
    terminator_queued: bool,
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
    /// Concealment faded the stream down; the next real frame must fade back in.
    resume_fade_in: bool,
    /// Last emitted (post-fade) sample, used to de-click hard stops.
    last_out_sample: f32,
    /// True if the session ended via an explicit Opus terminator (normal PTT release).
    ended_by_terminator: bool,
    /// True if resumed immediately after a network-timeout hangup; suppresses duplicate start beep.
    suppress_start_tone: bool,
    /// When the last packet of this session was pushed.
    last_push_at: Instant,
    /// Floor control: the server said the floor is idle; end once drained or quiet.
    idle_requested: bool,
    /// The spurt was ended by the server's IDLE (not by a terminator or the timeout).
    ended_by_idle: bool,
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
            diag: RxDiag::default(),
            terminator_queued: false,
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
            resume_fade_in: false,
            last_out_sample: 0.0,
            ended_by_terminator: false,
            suppress_start_tone: false,
            last_push_at: Instant::now(),
            idle_requested: false,
            ended_by_idle: false,
        })
    }

    /// The RX diag line's end field: terminator, idle (floor control) or timeout.
    fn end_reason(&self) -> &'static str {
        if self.ended_by_terminator {
            "terminator"
        } else if self.ended_by_idle {
            "idle"
        } else {
            "timeout"
        }
    }

    /// Fills `out_scratch[..FRAME_SIZE]` for a lost frame following WebRTC NetEQ discipline:
    /// misses 1-4 (0-40 ms) run plain Opus PLC, misses 5-8 (40-80 ms) run PLC with a linear
    /// fade to 0, and later misses emit silence without touching the decoder, so the last vowel
    /// is never stretched for hundreds of milliseconds.
    fn conceal_lost_frame(&mut self, use_fec: bool) {
        let miss = self.miss_count.max(1);
        if miss > PLC_FADE_END_FRAMES {
            self.diag.silent_conceal_frames += 1;
            self.out_scratch[..FRAME_SIZE].fill(0.0);
            self.resume_fade_in = true;
            return;
        }
        self.diag.plc_frames += 1;
        match self
            .decoder
            .decode_float(None, &mut self.out_scratch, FRAME_SIZE, use_fec)
        {
            Ok(n) if n >= FRAME_SIZE => {}
            _ => self.out_scratch[..FRAME_SIZE].fill(0.0),
        }
        if miss > PLC_FULL_FRAMES {
            let span = (PLC_FADE_END_FRAMES - PLC_FULL_FRAMES) as f32;
            let g0 = (PLC_FADE_END_FRAMES - miss + 1) as f32 / span;
            let g1 = (PLC_FADE_END_FRAMES - miss) as f32 / span;
            for (i, s) in self.out_scratch[..FRAME_SIZE].iter_mut().enumerate() {
                *s *= g0 + (g1 - g0) * (i as f32 / FRAME_SIZE as f32);
            }
            self.resume_fade_in = true;
        }
    }

    fn push_packet(&mut self, flags: u8, seq: i32, payload: &[u8]) {
        if payload.is_empty() || payload.len() > 4096 {
            return;
        }
        let Some((audio_len, terminator, hdr_len)) = udp::parse_opus_header(payload) else {
            return;
        };
        self.last_push_at = Instant::now();
        if terminator {
            self.terminator_queued = true;
        }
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
        self.diag
            .on_packet(seq, samples.max(FRAME_SIZE as i32) / FRAME_SIZE as i32);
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
            self.buffer
                .copy_within(self.last_consume..self.buffer_filled, 0);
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
                self.buffer
                    .resize(self.buffer_filled + MAX_OPUS_DECODE_SAMPLES, 0.0);
            }

            if !next_alive {
                // Spurt ended (terminator / timeout) earlier in this tick: pad with silence and
                // never pull or conceal further frames.
                self.out_scratch[..FRAME_SIZE].fill(0.0);
            } else {
                let ts = self.jitter.pointer_timestamp();
                let avail_packets = self
                    .jitter
                    .ctl_get_int(JITTER_BUFFER_GET_AVAILABLE_COUNT)
                    .unwrap_or(0)
                    .max(0) as f32;

                if self.idle_requested
                    && avail_packets < 1.0
                    && self.last_push_at.elapsed().as_millis() >= IDLE_END_NO_PACKET_MS
                {
                    // The server freed the floor, nothing more is queued and the stream has gone
                    // quiet: end the spurt now, like a terminator, with a de-clicked stop.
                    let tail = self.last_out_sample;
                    self.out_scratch[..FRAME_SIZE].fill(0.0);
                    for (i, s) in self.out_scratch[..TAIL_DECLICK_SAMPLES]
                        .iter_mut()
                        .enumerate()
                    {
                        *s = tail * (1.0 - i as f32 / TAIL_DECLICK_SAMPLES as f32);
                    }
                    self.ended_by_idle = true;
                    next_alive = false;
                    self.last_out_sample = 0.0;
                    self.buffer[self.buffer_filled..self.buffer_filled + FRAME_SIZE]
                        .copy_from_slice(&self.out_scratch[..FRAME_SIZE]);
                    self.buffer_filled += FRAME_SIZE;
                    continue;
                }

                // Startup prebuffer: the AudioTrack/AAudio loop pre-fills its ~80 ms FIFO in one
                // burst when a spurt starts. Pulling then would hit MISSING on packets that are
                // simply not due yet, inflating the adaptive margin and making Speex insert PLC
                // frames for the next ~0.5 s. Emit silence until a small cushion has arrived.
                // A queued terminator means the whole (short) spurt is already here.
                let prebuffer_target = if self.terminator_queued {
                    self.avg_avail.ceil()
                } else {
                    self.avg_avail.ceil().max(START_PREBUFFER_PACKETS)
                };
                if ts == 0 && avail_packets < prebuffer_target {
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
                        if let Some((size, has_term, hdr_len)) =
                            udp::parse_opus_header(&self.get_scratch[..pkt_len])
                            && hdr_len + size <= pkt_len
                        {
                            pkt_slice = Some((hdr_len, hdr_len + size, has_term));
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
                    self.diag.jb_miss += 1;
                    self.miss_count += 1;
                    self.clean_frame_streak = 0;
                    // Only a genuinely late packet widens the margin. JITTER_BUFFER_INSERTION is
                    // Speex deliberately growing its own delay; feeding it back into the margin
                    // makes Speex insert yet more frames (a self-sustaining PLC stutter loop).
                    if outcome.status == JITTER_BUFFER_MISSING
                        && self.current_margin_frames < MAX_JITTER_MARGIN_FRAMES
                    {
                        self.current_margin_frames =
                            (self.current_margin_frames + 2).min(MAX_JITTER_MARGIN_FRAMES);
                        self.diag.max_margin_frames =
                            self.diag.max_margin_frames.max(self.current_margin_frames);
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
                let mut hard_stop = false;
                match pkt_slice {
                    Some((off, end, true)) if off == end => {
                        // 0-byte terminator: the talk spurt is over. Never run Opus PLC here (a
                        // NULL decode synthesises up to 120 ms that repeats the last syllable).
                        self.out_scratch[..FRAME_SIZE].fill(0.0);
                        decoded_samples = FRAME_SIZE;
                        hard_stop = true;
                        self.ended_by_terminator = true;
                        next_alive = false;
                    }
                    Some((off, end, has_term)) if off < end => {
                        match self.decoder.decode_float(
                            Some(&self.get_scratch[off..end]),
                            &mut self.out_scratch,
                            MAX_OPUS_DECODE_SAMPLES,
                            false,
                        ) {
                            Ok(n) if n > 0 => {
                                decoded_samples = n;
                                self.diag.decoded_frames += (n / FRAME_SIZE) as u32;
                            }
                            _ => {
                                self.out_scratch[..FRAME_SIZE].fill(0.0);
                                decoded_samples = FRAME_SIZE;
                            }
                        }
                        if self.resume_fade_in {
                            self.resume_fade_in = false;
                            for (s, &f) in self.out_scratch[..FRAME_SIZE]
                                .iter_mut()
                                .zip(self.fade_in.iter())
                            {
                                *s *= f;
                            }
                        }
                        if has_term {
                            self.ended_by_terminator = true;
                            next_alive = false;
                        }
                    }
                    _ => {
                        // Lost or empty (non-terminator) frame: bounded concealment, 10 ms only.
                        decoded_samples = FRAME_SIZE;
                        self.conceal_lost_frame(use_fec);
                    }
                }
                if pkt_slice.is_some() {
                    self.jitter.update_delay();
                }
                let elapsed_us = start.elapsed().as_micros() as u64;
                *decode_avg_us = if *decode_avg_us == 0 {
                    elapsed_us
                } else {
                    (*decode_avg_us * 7 + elapsed_us) / 8
                };

                if hard_stop {
                    // De-click: ramp from the last emitted sample to silence over 1 ms.
                    let tail = self.last_out_sample;
                    for (i, s) in self.out_scratch[..TAIL_DECLICK_SAMPLES]
                        .iter_mut()
                        .enumerate()
                    {
                        *s = tail * (1.0 - i as f32 / TAIL_DECLICK_SAMPLES as f32);
                    }
                } else if !next_alive {
                    // Fade the *last* 10 ms of the final decoded block, so a 20 ms terminator
                    // packet is not cut off abruptly after a half-faded first frame.
                    let tail_start = decoded_samples.saturating_sub(FRAME_SIZE);
                    for (s, &f) in self.out_scratch[tail_start..tail_start + FRAME_SIZE]
                        .iter_mut()
                        .zip(self.fade_out.iter())
                    {
                        *s *= f;
                    }
                } else if ts == 0 {
                    for (s, &f) in self.out_scratch[..FRAME_SIZE]
                        .iter_mut()
                        .zip(self.fade_in.iter())
                    {
                        *s *= f;
                    }
                }

                let ticks = (decoded_samples / FRAME_SIZE).max(1);
                for _ in 0..ticks {
                    self.jitter.tick();
                }
            }

            self.last_out_sample = self.out_scratch[decoded_samples - 1];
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

/// Post-mix RX speaker-protection chain: 100 Hz small-speaker HPF -> transparent -1 dBFS soft
/// peak limiter. No denoiser / EQ / AGC here: the server-side DeepFilterNet3-LL stage already owns
/// denoising and loudness, and a client AGC would only pump the residual noise floor back up.
/// Operates on the normalised float mix so multi-speaker sums are soft-limited, not hard-clipped.
pub(crate) struct RxPostProcessor {
    hpf_100hz: BiquadFilter,
}

impl RxPostProcessor {
    pub(crate) fn new() -> Self {
        Self {
            hpf_100hz: BiquadFilter::high_pass(SAMPLE_RATE as f32, 100.0),
        }
    }

    pub(crate) fn process_to_i16(&mut self, mix: &[f32], out: &mut [i16]) {
        for (dst, &x) in out.iter_mut().zip(mix.iter()) {
            let y = soft_limit(self.hpf_100hz.process_sample(x));
            *dst = (y * 32_768.0)
                .clamp(f32::from(i16::MIN), f32::from(i16::MAX))
                .round() as i16;
        }
    }
}

/// Decodes a single MOP1 (`"MOP1"` + u32_le 16 kHz total samples + `[u16_le len + opus]*`)
/// clip natively to 48 kHz mono `i16` PCM (Opus decodes 16 kHz payloads directly at 48 kHz
/// without an external resampler) and appends scaled samples to `out`.
pub fn decode_mop1_to_48k(raw: &[u8], gain: f32, out: &mut Vec<i16>) -> usize {
    if raw.len() < 8 || &raw[0..4] != b"MOP1" {
        return 0;
    }
    let total_16k = u32::from_le_bytes([raw[4], raw[5], raw[6], raw[7]]) as usize;
    let target_48k = total_16k.saturating_mul(3);
    if target_48k == 0 || target_48k > (SAMPLE_RATE as usize) * 15 {
        return 0;
    }
    let Ok(mut decoder) = OpusDecoder::new(SAMPLE_RATE, 1) else {
        return 0;
    };
    let clamped_gain = gain.clamp(0.0, 2.0);
    let mut frame_pcm = [0i16; 960];
    let mut offset = 8usize;
    let mut written = 0usize;
    out.reserve(target_48k);
    while offset + 2 <= raw.len() && written < target_48k {
        let flen = u16::from_le_bytes([raw[offset], raw[offset + 1]]) as usize;
        offset += 2;
        if flen == 0 || offset + flen > raw.len() {
            break;
        }
        let pkt = &raw[offset..offset + flen];
        offset += flen;
        let Ok(n) = decoder.decode_short(Some(pkt), &mut frame_pcm, 960, false) else {
            break;
        };
        if n == 0 {
            continue;
        }
        let take = n.min(target_48k - written);
        for &s in &frame_pcm[..take] {
            let scaled = (f32::from(s) * clamped_gain)
                .clamp(f32::from(i16::MIN), f32::from(i16::MAX))
                .round() as i16;
            out.push(scaled);
        }
        written += take;
    }
    written
}

/// True if a Mumble Opus voice payload (after the session/sequence varints) has the terminator bit.
fn is_terminator_packet(payload: &[u8]) -> bool {
    matches!(udp::parse_opus_header(payload), Some((_, true, _)))
}

/// Manages all active RX speaker jitter buffers, Opus decoders, and mixing in native Rust.
pub struct RxMixerEngine {
    requested_samples: usize,
    sessions: HashMap<i32, RxSession>,
    active_speakers: HashSet<i32>,
    /// session -> (ended at, last pushed seq, ended by terminator, ended by IDLE)
    ended_sessions: HashMap<i32, (Instant, i32, bool, bool)>,
    mix_accum: Vec<f32>,
    post_proc: RxPostProcessor,
    tone_gen: RxToneGenerator,
    local_clip_pcm: Vec<i16>,
    local_clip_pos: usize,
    jitter_missing_frames: u64,
    decode_avg_us: u64,
    replay: Option<Arc<Mutex<ReplayStore>>>,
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
            local_clip_pcm: Vec::new(),
            local_clip_pos: 0,
            jitter_missing_frames: 0,
            decode_avg_us: 0,
            replay: None,
        }
    }

    /// Keeps a copy of the received voice in `store`, which outlives this mixer.
    pub fn set_replay_store(&mut self, store: Arc<Mutex<ReplayStore>>) {
        self.replay = Some(store);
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

    /// Plays a local UI/PTT tone, one of the `LOCAL_TONE_*` types.
    pub fn play_local_tone(&mut self, tone_type: i32) -> bool {
        match tone_type {
            LOCAL_TONE_STOP => {
                self.stop_local_playback();
                true
            }
            LOCAL_TONE_START => {
                self.tone_gen.enqueue_start_local();
                true
            }
            LOCAL_TONE_END => {
                self.tone_gen.enqueue_end_local();
                true
            }
            LOCAL_TONE_BUSY => {
                self.tone_gen.enqueue_busy_local();
                true
            }
            LOCAL_TONE_LOCK => {
                self.tone_gen.enqueue_lock_local();
                true
            }
            LOCAL_TONE_UNLOCK_ACK => {
                self.tone_gen.enqueue_unlock_ack_local();
                true
            }
            LOCAL_TONE_TOT_WARNING => {
                self.tone_gen.enqueue_tot_warning_local();
                true
            }
            LOCAL_TONE_SERVER_DOWN => {
                self.tone_gen.enqueue_server_down_local();
                true
            }
            _ => false,
        }
    }

    /// Decodes packed `[u32_le len + MOP1 bytes]*` voice clips to 48 kHz and queues them
    /// for unified playback on the active output stream. Returns total clip duration in ms.
    pub fn play_local_mop1_packed(&mut self, packed: &[u8], gain: f32) -> u32 {
        self.local_clip_pcm.clear();
        self.local_clip_pos = 0;
        let mut offset = 0usize;
        let mut voice_samples = 0usize;
        while offset + 4 <= packed.len() {
            let clen = u32::from_le_bytes([
                packed[offset],
                packed[offset + 1],
                packed[offset + 2],
                packed[offset + 3],
            ]) as usize;
            offset += 4;
            if clen == 0 || offset + clen > packed.len() {
                break;
            }
            voice_samples += decode_mop1_to_48k(
                &packed[offset..offset + clen],
                gain,
                &mut self.local_clip_pcm,
            );
            offset += clen;
        }
        if voice_samples == 0 {
            self.local_clip_pcm.clear();
            return 0;
        }
        let drain_samples = (SAMPLE_RATE as usize * TONE_DRAIN_TAIL_MS) / 1000;
        self.local_clip_pcm.resize(voice_samples + drain_samples, 0);
        ((voice_samples * 1000) / (SAMPLE_RATE as usize)).max(1) as u32
    }

    pub fn stop_local_playback(&mut self) {
        self.tone_gen.clear();
        self.local_clip_pcm.clear();
        self.local_clip_pos = 0;
    }

    #[inline]
    fn has_local_audio(&self) -> bool {
        self.tone_gen.has_pending() || self.local_clip_pos < self.local_clip_pcm.len()
    }

    fn mix_local_audio_into(&mut self, out_pcm: &mut [i16], talk_events: &mut Vec<(i32, u8)>) {
        self.tone_gen.mix_into(out_pcm);
        if let Some(offset) = self.tone_gen.take_permit_tone_end() {
            talk_events.push((
                i32::try_from(offset).unwrap_or(i32::MAX),
                TALK_EVENT_PERMIT_TONE_END,
            ));
        }
        if self.local_clip_pos < self.local_clip_pcm.len() {
            let rem = self.local_clip_pcm.len() - self.local_clip_pos;
            let take = rem.min(out_pcm.len());
            for (dst, &clip) in out_pcm[..take]
                .iter_mut()
                .zip(self.local_clip_pcm[self.local_clip_pos..self.local_clip_pos + take].iter())
            {
                let mixed = (i32::from(*dst) + i32::from(clip))
                    .clamp(i32::from(i16::MIN), i32::from(i16::MAX))
                    as i16;
                *dst = mixed;
            }
            self.local_clip_pos += take;
            if self.local_clip_pos >= self.local_clip_pcm.len() {
                self.local_clip_pcm.clear();
                self.local_clip_pos = 0;
            }
        }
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
            let mut suppress_start_tone = false;
            if let Some(&(ended_at, last_seq, ended_by_term, ended_by_idle)) =
                self.ended_sessions.get(&session_id)
            {
                let elapsed_ms = ended_at.elapsed().as_millis();
                if elapsed_ms < LATE_PACKET_SUPPRESS_MS
                    && seq <= last_seq
                    && last_seq.saturating_sub(seq) <= 32
                {
                    return;
                }
                // A spurt ended by IDLE before its tail arrived: the late tail, its terminator and
                // the server's resends of it, must not open a new spurt with a second start tone
                // and a second end tone. A real new spurt restarts its sequence numbers, or comes
                // after the next GRANTED, later than this window.
                if ended_by_idle
                    && elapsed_ms < LATE_PACKET_SUPPRESS_MS
                    && (is_terminator_packet(payload)
                        || seq <= last_seq.saturating_add(IDLE_LATE_TAIL_FRAMES))
                {
                    return;
                }
                if !ended_by_term && !ended_by_idle && elapsed_ms < START_TONE_TIMEOUT_COOLDOWN_MS {
                    suppress_start_tone = true;
                }
                self.ended_sessions.remove(&session_id);
            }
            if self.sessions.len() >= MAX_SESSIONS {
                return;
            }
            if let Ok(mut sess) = RxSession::new(self.requested_samples) {
                sess.suppress_start_tone = suppress_start_tone;
                self.sessions.insert(session_id, sess);
                if let Some(Ok(mut replay)) = self.replay.as_ref().map(|r| r.lock()) {
                    replay.begin(session_id, suppress_start_tone);
                }
            } else {
                return;
            }
        }
        if let Some(sess) = self.sessions.get_mut(&session_id) {
            sess.push_packet(flags, seq, payload);
            if let Some(Ok(mut replay)) = self.replay.as_ref().map(|r| r.lock()) {
                replay.record(session_id, seq, payload);
            }
        }
    }

    /// Floor control: the server says `session_id` no longer holds the floor (IDLE). If that
    /// session is still playing, its spurt ends once its jitter buffer has drained and no packet
    /// has arrived for 200 ms, instead of the 4 s timeout. Returns true if a session was marked.
    pub fn end_session_on_idle(&mut self, session_id: i32) -> bool {
        match self.sessions.get_mut(&session_id) {
            Some(sess) => {
                sess.idle_requested = true;
                true
            }
            None => false,
        }
    }

    /// Decodes active speakers and mixes into `out_pcm` (`len == requested_samples`).
    /// Returns `true` if audio (voice or pending signaling tone) was written, `false` if idle.
    pub fn mix_next_frame(
        &mut self,
        out_pcm: &mut [i16],
        talk_events: &mut Vec<(i32, u8)>,
    ) -> bool {
        talk_events.clear();
        if out_pcm.len() < self.requested_samples {
            return false;
        }
        let req = self.requested_samples;
        if self.sessions.is_empty() {
            if self.has_local_audio() {
                out_pcm[..req].fill(0);
                self.mix_local_audio_into(&mut out_pcm[..req], talk_events);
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
                    if was_empty && !sess.suppress_start_tone {
                        self.tone_gen.enqueue_start_rx();
                    }
                    sess.suppress_start_tone = false;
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
                    rx_diag_log(&sess.diag.summary(sid, sess.end_reason()));
                    self.ended_sessions.insert(
                        sid,
                        (
                            Instant::now(),
                            sess.last_pushed_seq,
                            sess.ended_by_terminator,
                            sess.ended_by_idle,
                        ),
                    );
                }
            }
            if self.has_local_audio() {
                out_pcm[..req].fill(0);
                self.mix_local_audio_into(&mut out_pcm[..req], talk_events);
                return true;
            }
            return false;
        }

        if self.mix_accum.len() < req {
            self.mix_accum.resize(req, 0.0);
        }
        self.mix_accum[..req].fill(0.0);
        for &sid in &active_ids {
            if let Some(sess) = self.sessions.get(&sid) {
                for (acc, &sample) in self.mix_accum[..req]
                    .iter_mut()
                    .zip(sess.buffer[..req].iter())
                {
                    *acc += sample;
                }
            }
        }
        self.post_proc
            .process_to_i16(&self.mix_accum[..req], &mut out_pcm[..req]);
        // Mix signaling tones and local voice announcements AFTER the speaker protection stage.
        self.mix_local_audio_into(&mut out_pcm[..req], talk_events);

        for sid in dead_ids {
            if let Some(sess) = self.sessions.remove(&sid) {
                rx_diag_log(&sess.diag.summary(sid, sess.end_reason()));
                self.ended_sessions.insert(
                    sid,
                    (
                        Instant::now(),
                        sess.last_pushed_seq,
                        sess.ended_by_terminator,
                        sess.ended_by_idle,
                    ),
                );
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
        self.stop_local_playback();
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
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 440.0 * (i as f32) / 48_000.0).sin() * 10_000.0)
                    as i16
            })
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

    fn encode_tone_packet(enc: &mut OpusEncoder, terminator: bool) -> Vec<u8> {
        let pcm_in: Vec<i16> = (0..960)
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 440.0 * (i as f32) / 48_000.0).sin() * 10_000.0)
                    as i16
            })
            .collect();
        let mut opus_buf = [0u8; 512];
        let len = enc.encode(&pcm_in, 960, &mut opus_buf).unwrap();
        make_mumble_opus_packet(&opus_buf[..len], terminator)
    }

    fn peak(pcm: &[i16]) -> u16 {
        pcm.iter().map(|s| s.unsigned_abs()).max().unwrap_or(0)
    }

    #[test]
    fn empty_terminator_never_synthesises_plc_tail() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        mixer.set_rx_tones_enabled(false);
        for seq in 0..3 {
            mixer.push_packet(5, 0, seq * 2, &encode_tone_packet(&mut enc, false));
        }
        // 0-byte Opus payload with the terminator bit (released PTT with an empty encoder buffer).
        mixer.push_packet(5, 0, 6, &make_mumble_opus_packet(&[], true));

        let mut out = [0i16; 960];
        let mut events = Vec::new();
        for _ in 0..3 {
            assert!(mixer.mix_next_frame(&mut out, &mut events));
            assert!(peak(&out) > 3_000, "voice frames must be audible");
        }
        assert!(mixer.mix_next_frame(&mut out, &mut events));
        assert!(events.contains(&(5, TALK_STATE_PASSIVE)));
        // Only the 1 ms de-click ramp and a decaying 100 Hz HPF transient may remain; a 120 ms
        // Opus PLC tail would hold a steady ~10 000 peak for the whole chunk.
        assert!(
            peak(&out[192..]) < 300,
            "terminator chunk must decay, peak={}",
            peak(&out[192..])
        );
        assert!(
            peak(&out[480..]) < 50,
            "terminator chunk must be silent, peak={}",
            peak(&out[480..])
        );
        assert!(!mixer.mix_next_frame(&mut out, &mut events));
        assert_eq!(mixer.active_session_count(), 0);
    }

    #[test]
    fn packet_loss_concealment_fades_out_within_80ms_then_times_out() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        mixer.set_rx_tones_enabled(false);
        for seq in 0..3 {
            mixer.push_packet(3, 0, seq * 2, &encode_tone_packet(&mut enc, false));
        }
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        for _ in 0..3 {
            assert!(mixer.mix_next_frame(&mut out, &mut events));
        }
        // Network stalls: chunks are 20 ms (2 concealment frames each). Misses 5-8 must fade.
        let mut chunk_peaks = Vec::new();
        let mut passive_after = None;
        for chunk in 0..220 {
            if !mixer.mix_next_frame(&mut out, &mut events) {
                break;
            }
            chunk_peaks.push(peak(&out));
            if events.contains(&(3, TALK_STATE_PASSIVE)) {
                passive_after = Some(chunk);
            }
        }
        // Misses 9+ (> 80 ms, i.e. from the 5th stalled chunk on) must be silent, not PLC-stretched.
        for (i, &p) in chunk_peaks.iter().enumerate().skip(4) {
            // Unbounded Opus PLC keeps emitting a ~100 peak buzz here; we must be truly silent.
            assert!(
                p <= 2,
                "chunk {i} should be silent after 80 ms of loss, peak={p}"
            );
        }
        // Must survive a 2 s mid-spurt UDP loss without timing out, then time out cleanly at
        // MAX_CONSEC_MISS (4 s = 200 chunks).
        let passive_chunk = passive_after.expect("session must time out to PASSIVE");
        assert!(
            (199..=202).contains(&passive_chunk),
            "expected timeout around 200 chunks (4 s), got {passive_chunk}"
        );
        assert_eq!(mixer.active_session_count(), 0);
    }

    #[test]
    fn late_tail_packets_after_terminator_are_not_replayed() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        mixer.set_rx_tones_enabled(false);
        mixer.push_packet(4, 0, 0, &encode_tone_packet(&mut enc, false));
        mixer.push_packet(4, 0, 2, &encode_tone_packet(&mut enc, true));
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        while mixer.mix_next_frame(&mut out, &mut events) {}
        assert_eq!(mixer.active_session_count(), 0);
        // Duplicate of the tail delivered late (e.g. 4G TCP retransmit): must not restart playback.
        mixer.push_packet(4, 0, 2, &encode_tone_packet(&mut enc, true));
        mixer.push_packet(4, 0, 0, &encode_tone_packet(&mut enc, false));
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
        // 50 ms permit tone + 100 ms drain tail = 150 ms -> 8 chunks of 20 ms, 3 of them audible
        assert_eq!(start_chunks, 8);
        assert_eq!(nonzero_chunks, 3);

        mixer.play_local_end_tone();
        let mut end_chunks = 0;
        while mixer.mix_next_frame(&mut out, &mut events) {
            end_chunks += 1;
            assert!(end_chunks < 20);
        }
        // 45ms roger beep + 100ms drain = 145ms -> 8 chunks of 20ms
        assert_eq!(end_chunks, 8);
    }

    fn permit_end_events(events: &[(i32, u8)]) -> Vec<i32> {
        events
            .iter()
            .filter(|&&(_, st)| st == TALK_EVENT_PERMIT_TONE_END)
            .map(|&(offset, _)| offset)
            .collect()
    }

    #[test]
    fn permit_tone_end_is_reported_once_at_its_last_sample() {
        let mut mixer = RxMixerEngine::new(960);
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        assert!(mixer.play_local_tone(1));
        let mut found = Vec::new();
        let mut chunk = 0usize;
        while mixer.mix_next_frame(&mut out, &mut events) {
            for offset in permit_end_events(&events) {
                found.push((chunk, offset));
            }
            chunk += 1;
            assert!(chunk < 20);
        }
        // 25 ms + 25 ms = 2400 samples: the last tone sample is sample 480 of chunk 2.
        assert_eq!(found, vec![(2, 480)]);
    }

    #[test]
    fn permit_tone_is_short_rising_and_click_free() {
        let mut mixer = RxMixerEngine::new(960);
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        mixer.play_local_start_tone();
        let mut pcm = Vec::new();
        while mixer.mix_next_frame(&mut out, &mut events) {
            pcm.extend_from_slice(&out);
        }
        let last_audible = pcm.iter().rposition(|&s| s != 0).unwrap();
        assert!(
            last_audible < 2400,
            "tone must end within 50 ms, ended at {last_audible}"
        );
        assert!(last_audible > 2300);
        // 5 ms raised-cosine ramps: the first and last samples of each half start near zero.
        let peak = f32::from(i16::MAX) * TONE_START_AMP;
        for &edge in &[0usize, 1199, 1200, 2399] {
            assert!(
                f32::from(pcm[edge].unsigned_abs()) < peak * 0.05,
                "click at {edge}"
            );
        }
        // Rising: count zero crossings in each 25 ms half (900 Hz ~ 45, 1200 Hz ~ 60).
        let crossings = |s: &[i16]| s.windows(2).filter(|w| (w[0] < 0) != (w[1] < 0)).count();
        let low = crossings(&pcm[240..960]);
        let high = crossings(&pcm[1440..2160]);
        assert!(
            high > low,
            "expected a rising pair, got {low} then {high} crossings"
        );
    }

    #[test]
    fn permit_tone_end_offset_points_inside_a_chunk() {
        // 441-sample chunks put the 2400th sample at offset 2400 - 5 * 441 = 195 of chunk 5.
        let mut mixer = RxMixerEngine::new(441);
        mixer.requested_samples = 441;
        let mut out = [0i16; 441];
        let mut events = Vec::new();
        mixer.play_local_start_tone();
        let mut found = Vec::new();
        let mut chunk = 0usize;
        while mixer.mix_next_frame(&mut out, &mut events) {
            for offset in permit_end_events(&events) {
                found.push((chunk, offset));
            }
            chunk += 1;
            assert!(chunk < 40);
        }
        assert_eq!(found, vec![(5, 195)]);
    }

    #[test]
    fn other_tones_and_a_stopped_permit_tone_report_no_end() {
        let mut mixer = RxMixerEngine::new(960);
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        for tone_id in 2..=7 {
            assert!(mixer.play_local_tone(tone_id));
            while mixer.mix_next_frame(&mut out, &mut events) {
                assert!(permit_end_events(&events).is_empty(), "tone {tone_id}");
            }
        }
        assert!(mixer.play_local_tone(1));
        assert!(mixer.mix_next_frame(&mut out, &mut events));
        assert!(mixer.play_local_tone(0));
        assert!(!mixer.mix_next_frame(&mut out, &mut events));
        assert!(permit_end_events(&events).is_empty());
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

    #[test]
    fn all_ui_local_tones_play_and_stop_cleanly() {
        let mut mixer = RxMixerEngine::new(960);
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        for tone_id in 1..=7 {
            assert!(mixer.play_local_tone(tone_id));
            let mut chunks = 0;
            let mut nonzero = false;
            while mixer.mix_next_frame(&mut out, &mut events) {
                if out.iter().any(|&s| s != 0) {
                    nonzero = true;
                }
                chunks += 1;
                assert!(chunks < 40);
            }
            assert!(nonzero, "tone {tone_id} must produce audible PCM");
        }
        assert!(mixer.play_local_tone(6));
        assert!(mixer.play_local_tone(0)); // stop immediately
        assert!(!mixer.mix_next_frame(&mut out, &mut events));
    }

    #[test]
    fn mop1_16k_voice_clip_decodes_to_48k_and_plays() {
        let mut enc16 = OpusEncoder::new(16_000, 1, OPUS_APPLICATION_VOIP).unwrap();
        let pcm16: Vec<i16> = (0..320)
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 500.0 * (i as f32) / 16_000.0).sin() * 12_000.0)
                    as i16
            })
            .collect();
        let mut opus_buf = [0u8; 256];
        let len = enc16.encode(&pcm16, 320, &mut opus_buf).unwrap();

        let mut mop1 = Vec::new();
        mop1.extend_from_slice(b"MOP1");
        mop1.extend_from_slice(&320u32.to_le_bytes());
        mop1.extend_from_slice(&(len as u16).to_le_bytes());
        mop1.extend_from_slice(&opus_buf[..len]);

        let mut packed = Vec::new();
        packed.extend_from_slice(&(mop1.len() as u32).to_le_bytes());
        packed.extend_from_slice(&mop1);

        let mut mixer = RxMixerEngine::new(960);
        let dur_ms = mixer.play_local_mop1_packed(&packed, 0.5);
        assert_eq!(dur_ms, 20);

        let mut out = [0i16; 960];
        let mut events = Vec::new();
        let mut chunks = 0;
        let mut nonzero = false;
        while mixer.mix_next_frame(&mut out, &mut events) {
            if out.iter().any(|&s| s != 0) {
                nonzero = true;
            }
            chunks += 1;
            assert!(chunks < 15);
        }
        assert!(nonzero);
        // 20ms voice (1 chunk) + 100ms drain (5 chunks) = 6 chunks
        assert_eq!(chunks, 6);
    }

    /// Replays a 5 s utterance in 1 ms steps: 20 ms packets arrive in order with bounded Wi-Fi
    /// jitter (no loss), and an AudioTrack-like consumer keeps a FIFO of `fifo_cap_ms` topped up in
    /// 20 ms chunks, draining it in `hal_period_ms` steps. Returns (jitter misses, PLC frames).
    fn simulate_on_time_stream(
        max_jitter_ms: u64,
        hal_period_ms: u64,
        fifo_cap_ms: u64,
    ) -> (u64, u32) {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        mixer.set_rx_tones_enabled(false);
        const PKTS: u64 = 250;
        // Deterministic LCG jitter, arrivals kept monotonic (field logs showed late_or_dup=0).
        let mut rng: u64 = 0x2545_F491_4F6C_DD1D;
        let mut arrivals = Vec::with_capacity(PKTS as usize);
        let mut last = 0u64;
        for i in 0..PKTS {
            rng = rng.wrapping_mul(6_364_136_223_846_793_005).wrapping_add(1);
            let jitter = if max_jitter_ms == 0 {
                0
            } else {
                (rng >> 33) % (max_jitter_ms + 1)
            };
            let t = (i * 20 + jitter).max(last);
            arrivals.push(t);
            last = t;
        }
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        let mut next_pkt = 0usize;
        let mut fifo_ms: u64 = 0;
        let mut started = false;
        let mut plc_frames = 0u32;
        for now in 0..(PKTS * 20 + 400) {
            while next_pkt < arrivals.len() && arrivals[next_pkt] <= now {
                let seq = (next_pkt as i32) * 2;
                let last_pkt = next_pkt as u64 == PKTS - 1;
                mixer.push_packet(9, 0, seq, &encode_tone_packet(&mut enc, last_pkt));
                next_pkt += 1;
                started = true;
            }
            if !started {
                continue;
            }
            if now % hal_period_ms == 0 {
                fifo_ms = fifo_ms.saturating_sub(hal_period_ms);
            }
            while fifo_ms + 20 <= fifo_cap_ms {
                if let Some(sess) = mixer.sessions.get(&9) {
                    plc_frames = sess.diag.plc_frames;
                }
                if !mixer.mix_next_frame(&mut out, &mut events) {
                    break;
                }
                fifo_ms += 20;
            }
        }
        (mixer.jitter_missing_frames(), plc_frames)
    }

    #[test]
    fn on_time_stream_plays_without_concealment() {
        // Before the startup-prebuffer and insertion-feedback fixes this loss-free, on-time stream
        // still concealed 19-24 frames per 5 s utterance (AudioTrack pre-fill burst at spurt start
        // pushed the margin to 100 ms, then Speex filled the gap with PLC insertions).
        // The start prebuffer must hold for the shorter trial buffers (60, 40 ms) as well.
        for fifo in [80, 60, 40] {
            for (jitter, period) in [(0, 20), (28, 20), (28, 40), (40, 20)] {
                let (misses, plc) = simulate_on_time_stream(jitter, period, fifo);
                assert!(
                    plc == 0,
                    "loss-free stream must not be concealed (jitter<= {jitter}ms, \
                     period {period}ms, fifo {fifo}ms): jb_miss={misses} plc={plc}"
                );
            }
        }
    }

    /// Mixes until idle (bounded), counting this session's talk-state events.
    fn mix_counting(mixer: &mut RxMixerEngine, sid: i32, max_frames: usize) -> (u32, u32) {
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        let (mut talking, mut passive) = (0, 0);
        for _ in 0..max_frames {
            let busy = mixer.mix_next_frame(&mut out, &mut events);
            for &(s, st) in &events {
                if s == sid && st == TALK_STATE_PASSIVE {
                    passive += 1;
                } else if s == sid {
                    talking += 1;
                }
            }
            if !busy {
                break;
            }
        }
        (talking, passive)
    }

    #[test]
    fn duplicated_terminators_from_the_server_resend_give_one_end_tone() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        mixer.push_packet(5, 0, 0, &encode_tone_packet(&mut enc, false));
        let term = encode_tone_packet(&mut enc, true);
        mixer.push_packet(5, 0, 2, &term);
        // The server sends the same terminator datagram twice more, 20 and 40 ms later: one
        // arrives while the spurt still plays, one after it has ended.
        mixer.push_packet(5, 0, 2, &term);
        let (talking, passive) = mix_counting(&mut mixer, 5, 400);
        mixer.push_packet(5, 0, 2, &term);
        let (talking2, passive2) = mix_counting(&mut mixer, 5, 400);
        assert_eq!((talking, passive), (1, 1));
        assert_eq!((talking2, passive2), (0, 0));
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
        assert_eq!(mixer.active_session_count(), 0);
    }

    #[test]
    fn idle_ends_a_drained_spurt_at_once_instead_of_the_timeout() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        for seq in [0, 2, 4] {
            mixer.push_packet(6, 0, seq, &encode_tone_packet(&mut enc, false));
        }
        // Play out what arrived; the terminator is lost, so the session lingers (4 s timeout).
        let (talking, passive) = mix_counting(&mut mixer, 6, 20);
        assert_eq!((talking, passive), (1, 0));
        assert_eq!(mixer.active_session_count(), 1);
        assert!(!mixer.end_session_on_idle(99)); // unknown session: nothing to end
        assert!(mixer.end_session_on_idle(6));
        // Drained, but a packet arrived just now: the spurt waits for 200 ms of quiet.
        let (_, passive) = mix_counting(&mut mixer, 6, 3);
        assert_eq!(passive, 0);
        std::thread::sleep(std::time::Duration::from_millis(
            IDLE_END_NO_PACKET_MS as u64 + 10,
        ));
        // Drained and quiet: the spurt ends within a frame or two and the end tone plays once.
        let (_, passive) = mix_counting(&mut mixer, 6, 3);
        assert_eq!(passive, 1);
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
        mix_counting(&mut mixer, 6, 400);
        assert_eq!(mixer.active_session_count(), 0);
        // The lost terminator (and its resends) arriving late must not give a second end tone.
        let term = encode_tone_packet(&mut enc, true);
        mixer.push_packet(6, 0, 6, &term);
        mixer.push_packet(6, 0, 6, &term);
        let (talking, passive) = mix_counting(&mut mixer, 6, 400);
        assert_eq!((talking, passive), (0, 0));
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
    }

    #[test]
    fn late_tail_after_an_idle_end_gives_no_second_start_or_end_tone() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        for seq in [0, 2, 4] {
            mixer.push_packet(7, 0, seq, &encode_tone_packet(&mut enc, false));
        }
        assert!(mixer.end_session_on_idle(7));
        std::thread::sleep(std::time::Duration::from_millis(
            IDLE_END_NO_PACKET_MS as u64 + 10,
        ));
        let (talking, passive) = mix_counting(&mut mixer, 7, 400);
        assert_eq!((talking, passive), (1, 1));
        let start_tones = mixer.tone_gen.start_rx_enqueued;
        // The tail that IDLE overtook: voice past the last sequence number, then its terminator.
        for seq in [6, 8, 10] {
            mixer.push_packet(7, 0, seq, &encode_tone_packet(&mut enc, false));
        }
        mixer.push_packet(7, 0, 12, &encode_tone_packet(&mut enc, true));
        let (talking, passive) = mix_counting(&mut mixer, 7, 400);
        assert_eq!((talking, passive), (0, 0));
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
        assert_eq!(mixer.tone_gen.start_rx_enqueued, start_tones);
        assert_eq!(mixer.active_session_count(), 0);
    }

    #[test]
    fn idle_never_cuts_queued_voice_even_after_the_quiet_period() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        for seq in (0..40).step_by(2) {
            mixer.push_packet(9, 0, seq, &encode_tone_packet(&mut enc, false));
        }
        assert!(mixer.end_session_on_idle(9));
        // No packet for longer than the quiet period, but 20 packets are still queued.
        std::thread::sleep(std::time::Duration::from_millis(
            IDLE_END_NO_PACKET_MS as u64 + 50,
        ));
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        let mut voiced_frames = 0;
        let mut ended_at = None;
        for frame in 0..80 {
            if !mixer.mix_next_frame(&mut out, &mut events) {
                break;
            }
            if events.contains(&(9, TALK_STATE_PASSIVE)) {
                ended_at = Some(frame);
            } else if ended_at.is_none() && out.iter().any(|&s| s != 0) {
                voiced_frames += 1;
            }
        }
        assert!(voiced_frames >= 18, "voiced {voiced_frames}");
        assert!(ended_at.expect("the spurt ended") < 50);
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
    }

    #[test]
    fn idle_lets_queued_voice_play_out_first() {
        let mut enc = OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap();
        let mut mixer = RxMixerEngine::new(960);
        for seq in (0..20).step_by(2) {
            mixer.push_packet(8, 0, seq, &encode_tone_packet(&mut enc, false));
        }
        assert!(mixer.end_session_on_idle(8));
        // The stream has been quiet for the quiet period; mixing runs faster than real time.
        std::thread::sleep(std::time::Duration::from_millis(
            IDLE_END_NO_PACKET_MS as u64 + 10,
        ));
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        let mut voiced_frames = 0;
        let mut ended_at = None;
        for frame in 0..60 {
            if !mixer.mix_next_frame(&mut out, &mut events) {
                break;
            }
            if events.contains(&(8, TALK_STATE_PASSIVE)) {
                ended_at = Some(frame);
            } else if ended_at.is_none() && out.iter().any(|&s| s != 0) {
                voiced_frames += 1;
            }
        }
        // All ten 20 ms packets play before the spurt ends, well before the 4 s timeout.
        assert!(voiced_frames >= 8, "voiced {voiced_frames}");
        let ended_at = ended_at.expect("the spurt ended");
        assert!(ended_at < 30, "ended at frame {ended_at}");
        assert_eq!(mixer.tone_gen.end_rx_enqueued, 1);
    }
}
