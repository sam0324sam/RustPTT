//! Replay of the last thing somebody else said.
//!
//! [`ReplayStore`] keeps the Opus packets of the latest spurt, in memory only. It lives outside
//! the mixer, which is destroyed with the connection: the last words before a lost link are the
//! ones worth hearing again. [`ReplayPlayer`] decodes them packet by packet.
//!
//! Live voice wins: every new voice packet changes [`ReplayStore::serial`], and a player that
//! started before it ends.

use std::sync::Mutex;
use std::time::{Duration, Instant};

use rustptt_wire::udp;

use crate::OpusDecoder;
use crate::rx_mixer::RxPostProcessor;

const SAMPLE_RATE: i32 = 48_000;
/// Sequence numbers count 10 ms frames.
const FRAME_SIZE: usize = 480;
/// The largest Opus packet, 120 ms: what [`ReplayPlayer::next`] may write at once.
pub const MAX_REPLAY_SAMPLES: usize = FRAME_SIZE * 12;
/// A press ends after 60 s. The server's 32 kbit/s make that 240 KB; without its denoiser the
/// sender's own bitrate, up to twice that, comes through.
const MAX_BYTES: usize = 512 * 1024;
const MAX_PACKETS: usize = 6_500; // 65 s of 10 ms packets
const MAX_PACKET_BYTES: usize = 4_096;
/// Without a terminator, a spurt this quiet is over (or its link is).
const LIVE_QUIET: Duration = Duration::from_millis(500);
/// A gap of lost packets: this much is concealed, then silence, and the rest is left out.
const CONCEAL_FRAMES: i32 = 4;
const MAX_GAP_FRAMES: i32 = 30;

#[derive(Clone, Copy)]
struct Packet {
    seq: i32,
    start: usize,
    len: usize,
}

/// The latest spurt of another user, still compressed. All room is reserved up front: recording
/// runs on the receive path and must not allocate.
pub struct ReplayStore {
    bytes: Vec<u8>,
    packets: Vec<Packet>,
    session: Option<i32>,
    /// A spurt that began but has brought no voice yet; it must not wipe the one we have.
    beginning: Option<i32>,
    serial: u64,
    last_voice: Option<Instant>,
    terminated: bool,
}

impl Default for ReplayStore {
    fn default() -> Self {
        Self::new()
    }
}

impl ReplayStore {
    #[must_use]
    pub fn new() -> Self {
        Self {
            bytes: Vec::with_capacity(MAX_BYTES),
            packets: Vec::with_capacity(MAX_PACKETS),
            session: None,
            beginning: None,
            serial: 0,
            last_voice: None,
            terminated: true,
        }
    }

    /// `session` starts to talk. `resumed`: the same spurt goes on after a hole in the network.
    pub fn begin(&mut self, session: i32, resumed: bool) {
        if !(resumed && self.session == Some(session)) {
            self.beginning = Some(session);
        }
    }

    /// One packet the mixer accepted: Mumble's Opus header, then the Opus data.
    pub fn record(&mut self, session: i32, seq: i32, payload: &[u8]) {
        let Some((len, terminator, header)) = udp::parse_opus_header(payload) else {
            return;
        };
        let voice = payload.get(header..header + len).unwrap_or_default();
        if !voice.is_empty() && voice.len() <= MAX_PACKET_BYTES {
            self.record_voice(session, seq, voice);
        }
        if terminator && self.session == Some(session) {
            self.terminated = true;
        }
    }

    fn record_voice(&mut self, session: i32, seq: i32, voice: &[u8]) {
        if self.beginning == Some(session) {
            self.beginning = None;
            self.session = Some(session);
            self.bytes.clear();
            self.packets.clear();
            self.terminated = false;
        }
        if self.session != Some(session) {
            // Two talk at once: the one who began last is kept, but both are live.
            self.serial += 1;
            return;
        }
        // UDP may swap packets, and a copy may come over both transports.
        let at = self.packets.iter().rposition(|p| p.seq <= seq);
        if at.is_some_and(|i| self.packets[i].seq == seq) {
            return;
        }
        self.serial += 1;
        self.last_voice = Some(Instant::now());
        if self.packets.len() == MAX_PACKETS || self.bytes.len() + voice.len() > MAX_BYTES {
            return;
        }
        let packet = Packet {
            seq,
            start: self.bytes.len(),
            len: voice.len(),
        };
        self.bytes.extend_from_slice(voice);
        self.packets.insert(at.map_or(0, |i| i + 1), packet);
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.packets.is_empty()
    }

    /// Somebody is talking right now.
    #[must_use]
    pub fn is_live(&self) -> bool {
        !self.terminated && self.last_voice.is_some_and(|t| t.elapsed() < LIVE_QUIET)
    }

    /// Changes with every new voice packet.
    #[must_use]
    pub fn serial(&self) -> u64 {
        self.serial
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum ReplayStep {
    /// This many samples were written.
    Samples(usize),
    /// Everything was played.
    Done,
    /// Somebody talks: stop at once.
    Interrupted,
}

/// Plays what the store held when it was made.
pub struct ReplayPlayer {
    decoder: OpusDecoder,
    post: RxPostProcessor,
    serial: u64,
    index: usize,
    /// The sequence number that follows the last packet played.
    expected_seq: Option<i32>,
    /// Frames of the current gap already filled.
    gap_done: i32,
    packet: Vec<u8>,
    pcm: Vec<f32>,
}

impl ReplayPlayer {
    /// # Errors
    /// The Opus error, if there is no decoder.
    pub fn new(serial: u64) -> Result<Self, i32> {
        Ok(Self {
            decoder: OpusDecoder::new(SAMPLE_RATE, 1)?,
            post: RxPostProcessor::new(),
            serial,
            index: 0,
            expected_seq: None,
            gap_done: 0,
            packet: Vec::with_capacity(MAX_PACKET_BYTES),
            pcm: vec![0.0; MAX_REPLAY_SAMPLES],
        })
    }

    /// Writes the next piece to `out`, which must hold [`MAX_REPLAY_SAMPLES`]. The store is locked
    /// only to copy one packet out, never while decoding: the receive path needs it too.
    pub fn next(&mut self, store: &Mutex<ReplayStore>, out: &mut [i16]) -> ReplayStep {
        loop {
            let gap = {
                let Ok(store) = store.lock() else {
                    return ReplayStep::Done;
                };
                if store.serial != self.serial {
                    return ReplayStep::Interrupted;
                }
                let Some(&next) = store.packets.get(self.index) else {
                    return ReplayStep::Done;
                };
                let gap = self
                    .expected_seq
                    .map_or(0, |e| next.seq.saturating_sub(e).clamp(0, MAX_GAP_FRAMES));
                if self.gap_done >= gap {
                    self.packet.clear();
                    self.packet
                        .extend_from_slice(&store.bytes[next.start..next.start + next.len]);
                    self.index += 1;
                    self.gap_done = 0;
                    self.expected_seq = Some(next.seq);
                    0
                } else {
                    gap
                }
            };
            let samples = if gap > 0 {
                self.fill_gap(gap)
            } else {
                match self.decoder.decode_float(
                    Some(&self.packet),
                    &mut self.pcm,
                    MAX_REPLAY_SAMPLES,
                    false,
                ) {
                    Ok(n) if n > 0 => {
                        let frames = i32::try_from(n / FRAME_SIZE).unwrap_or(0).max(1);
                        self.expected_seq = self.expected_seq.map(|s| s.saturating_add(frames));
                        n
                    }
                    _ => continue, // a broken packet: the next one shows the gap
                }
            };
            let samples = samples.min(out.len());
            self.post
                .process_to_i16(&self.pcm[..samples], &mut out[..samples]);
            return ReplayStep::Samples(samples);
        }
    }

    /// One frame of a gap: concealed and faded out at first, silent after that.
    fn fill_gap(&mut self, gap: i32) -> usize {
        let done = self.gap_done;
        self.gap_done += 1;
        let frame = &mut self.pcm[..FRAME_SIZE];
        if done >= CONCEAL_FRAMES
            || self
                .decoder
                .decode_float(None, frame, FRAME_SIZE, false)
                .is_err()
        {
            frame.fill(0.0);
        } else if gap > CONCEAL_FRAMES {
            for (i, s) in frame.iter_mut().enumerate() {
                let at = done as f32 + i as f32 / FRAME_SIZE as f32;
                *s *= 1.0 - at / CONCEAL_FRAMES as f32;
            }
        }
        FRAME_SIZE
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rx_mixer::RxMixerEngine;
    use crate::{OPUS_APPLICATION_VOIP, OpusEncoder};
    use std::sync::Arc;

    /// A talker sending 20 ms packets of a tone; each amplitude tells its spurts apart.
    struct Talker {
        encoder: OpusEncoder,
        amplitude: f32,
        phase: f32,
    }

    impl Talker {
        fn new(amplitude: f32) -> Self {
            Self {
                encoder: OpusEncoder::new(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP).unwrap(),
                amplitude,
                phase: 0.0,
            }
        }

        fn packet(&mut self, terminator: bool) -> Vec<u8> {
            let pcm: Vec<i16> = (0..960)
                .map(|_| {
                    self.phase += 440.0 * std::f32::consts::TAU / SAMPLE_RATE as f32;
                    (self.phase.sin() * self.amplitude) as i16
                })
                .collect();
            let mut opus = [0u8; 1_000];
            let n = self.encoder.encode(&pcm, 960, &mut opus).unwrap();
            wrap(&opus[..n], terminator)
        }
    }

    fn wrap(opus: &[u8], terminator: bool) -> Vec<u8> {
        let header = opus.len() | if terminator { 1 << 13 } else { 0 };
        let mut out = vec![(header >> 8) as u8 | 0x80, (header & 0xFF) as u8];
        out.extend_from_slice(opus);
        out
    }

    fn setup() -> (RxMixerEngine, Arc<Mutex<ReplayStore>>) {
        let store = Arc::new(Mutex::new(ReplayStore::new()));
        let mut mixer = RxMixerEngine::new(960);
        mixer.set_replay_store(store.clone());
        (mixer, store)
    }

    fn talk(mixer: &mut RxMixerEngine, session: i32, amplitude: f32, packets: i32) {
        let mut talker = Talker::new(amplitude);
        for i in 0..packets {
            mixer.push_packet(session, 0, i * 2, &talker.packet(i == packets - 1));
        }
    }

    /// Plays the mixer until its spurts are over.
    fn drain(mixer: &mut RxMixerEngine) {
        let mut out = [0i16; 960];
        let mut events = Vec::new();
        for _ in 0..2_000 {
            mixer.mix_next_frame(&mut out, &mut events);
            if mixer.active_session_count() == 0 {
                return;
            }
        }
        panic!("the spurt never ended");
    }

    fn player(store: &Mutex<ReplayStore>) -> ReplayPlayer {
        ReplayPlayer::new(store.lock().unwrap().serial()).unwrap()
    }

    fn play(store: &Mutex<ReplayStore>) -> (Vec<i16>, ReplayStep) {
        let mut player = player(store);
        let mut out = [0i16; MAX_REPLAY_SAMPLES];
        let mut all = Vec::new();
        loop {
            match player.next(store, &mut out) {
                ReplayStep::Samples(n) => all.extend_from_slice(&out[..n]),
                end => return (all, end),
            }
        }
    }

    fn peak(pcm: &[i16]) -> u16 {
        pcm.iter().map(|s| s.unsigned_abs()).max().unwrap_or(0)
    }

    #[test]
    fn the_last_spurt_is_replayed_whole_and_again() {
        let (mut mixer, store) = setup();
        talk(&mut mixer, 5, 8_000.0, 50);
        for _ in 0..2 {
            let (pcm, end) = play(&store);
            assert_eq!(end, ReplayStep::Done);
            assert_eq!(pcm.len(), 50 * 960);
            assert!((6_000..10_000).contains(&peak(&pcm)), "{}", peak(&pcm));
        }
    }

    #[test]
    fn a_new_spurt_replaces_the_old_one() {
        let (mut mixer, store) = setup();
        talk(&mut mixer, 5, 16_000.0, 50);
        drain(&mut mixer);
        talk(&mut mixer, 6, 4_000.0, 20);
        let (pcm, _) = play(&store);
        assert_eq!(pcm.len(), 20 * 960);
        assert!(peak(&pcm) < 6_000);
        drain(&mut mixer);
        // The same user again: their sequence numbers start over.
        talk(&mut mixer, 6, 16_000.0, 10);
        let (pcm, _) = play(&store);
        assert_eq!(pcm.len(), 10 * 960);
        assert!(peak(&pcm) > 12_000);
    }

    #[test]
    fn it_outlives_the_mixer_of_a_lost_connection() {
        let (mut mixer, store) = setup();
        let mut talker = Talker::new(8_000.0);
        for i in 0..30 {
            mixer.push_packet(5, 0, i * 2, &talker.packet(false)); // no terminator came
        }
        drop(mixer);
        assert_eq!(play(&store).0.len(), 30 * 960);
        let mut next = RxMixerEngine::new(960);
        next.set_replay_store(store.clone());
        assert!(!store.lock().unwrap().is_empty());
    }

    #[test]
    fn a_new_voice_packet_interrupts_the_replay() {
        let (mut mixer, store) = setup();
        talk(&mut mixer, 5, 8_000.0, 50);
        drain(&mut mixer);
        let mut player = player(&store);
        let mut out = [0i16; MAX_REPLAY_SAMPLES];
        assert_eq!(player.next(&store, &mut out), ReplayStep::Samples(960));
        let mut live = Talker::new(8_000.0);
        mixer.push_packet(7, 0, 0, &live.packet(false));
        assert_eq!(player.next(&store, &mut out), ReplayStep::Interrupted);
        assert_eq!(player.next(&store, &mut out), ReplayStep::Interrupted);
    }

    #[test]
    fn voice_after_the_last_packet_still_interrupts() {
        let (mut mixer, store) = setup();
        talk(&mut mixer, 5, 8_000.0, 1);
        drain(&mut mixer);
        let mut player = player(&store);
        let mut out = [0i16; MAX_REPLAY_SAMPLES];
        player.next(&store, &mut out);
        assert_eq!(player.next(&store, &mut out), ReplayStep::Done);
        talk(&mut mixer, 6, 8_000.0, 1);
        assert_eq!(player.next(&store, &mut out), ReplayStep::Interrupted);
    }

    #[test]
    fn both_of_two_talkers_interrupt_and_the_later_one_is_kept() {
        let (mut mixer, store) = setup();
        let (mut a, mut b) = (Talker::new(16_000.0), Talker::new(4_000.0));
        for i in 0..20 {
            mixer.push_packet(5, 0, i * 2, &a.packet(false));
            let before = store.lock().unwrap().serial();
            mixer.push_packet(6, 0, i * 2, &b.packet(false));
            mixer.push_packet(5, 0, i * 2 + 2, &a.packet(false));
            assert!(store.lock().unwrap().serial() > before);
        }
        let (pcm, _) = play(&store);
        assert_eq!(pcm.len(), 20 * 960);
        assert!(peak(&pcm) < 6_000);
    }

    #[test]
    fn an_empty_spurt_keeps_the_last_words_and_does_not_interrupt() {
        let (mut mixer, store) = setup();
        talk(&mut mixer, 5, 8_000.0, 10);
        drain(&mut mixer);
        let serial = store.lock().unwrap().serial();
        mixer.push_packet(6, 0, 0, &wrap(&[], true));
        assert_eq!(store.lock().unwrap().serial(), serial);
        assert_eq!(play(&store).0.len(), 10 * 960);
    }

    #[test]
    fn swapped_and_repeated_packets_are_put_right() {
        let mut talker = Talker::new(8_000.0);
        let packets: Vec<_> = (0..10).map(|_| talker.packet(false)).collect();
        let orders: [&[usize]; 2] = [
            &[0, 1, 2, 3, 4, 5, 6, 7, 8, 9],
            &[1, 0, 2, 4, 4, 3, 5, 6, 7, 7, 9, 8, 0],
        ];
        let played = orders.map(|order| {
            let (mut mixer, store) = setup();
            for &i in order {
                mixer.push_packet(5, 0, i as i32 * 2, &packets[i]);
            }
            play(&store).0
        });
        assert_eq!(played[0].len(), 10 * 960);
        assert!(played[0] == played[1], "same sound in either order");
    }

    #[test]
    fn a_lost_packet_is_concealed_and_a_long_gap_shortened() {
        for (lost_frames, filled) in [(2, 2), (30, 30), (300, 30)] {
            let (mut mixer, store) = setup();
            let mut talker = Talker::new(8_000.0);
            for i in 0..10 {
                mixer.push_packet(5, 0, i * 2, &talker.packet(false));
            }
            for i in 10..20 {
                mixer.push_packet(5, 0, i * 2 + lost_frames, &talker.packet(false));
            }
            let (pcm, _) = play(&store);
            assert_eq!(pcm.len(), 20 * 960 + filled * FRAME_SIZE, "{lost_frames}");
        }
    }

    #[test]
    fn a_minute_fits_and_nothing_is_allocated_while_recording() {
        let mut store = ReplayStore::new();
        let room = (store.bytes.capacity(), store.packets.capacity());
        store.begin(5, false);
        // 64 kbit/s for a minute, then far more than one press can bring.
        for i in 0..6_000 {
            store.record(5, i * 2, &wrap(&[1; 160], false));
            if i == 2_999 {
                assert_eq!(store.packets.len(), 3_000);
            }
        }
        assert!(store.bytes.len() <= MAX_BYTES);
        assert_eq!((store.bytes.capacity(), store.packets.capacity()), room);
    }

    #[test]
    fn it_is_live_until_the_terminator() {
        let (mut mixer, store) = setup();
        assert!(store.lock().unwrap().is_empty());
        assert!(!store.lock().unwrap().is_live());
        let mut talker = Talker::new(8_000.0);
        mixer.push_packet(5, 0, 0, &talker.packet(false));
        assert!(store.lock().unwrap().is_live());
        mixer.push_packet(5, 0, 2, &talker.packet(true));
        assert!(!store.lock().unwrap().is_live());
    }

    #[test]
    fn a_spurt_without_a_terminator_is_over_when_it_falls_quiet() {
        let (mut mixer, store) = setup();
        let mut talker = Talker::new(8_000.0);
        mixer.push_packet(5, 0, 0, &talker.packet(false));
        std::thread::sleep(LIVE_QUIET + Duration::from_millis(20));
        assert!(!store.lock().unwrap().is_live());
    }

    #[test]
    fn a_spurt_that_goes_on_after_a_hole_stays_one() {
        let mut store = ReplayStore::new();
        store.begin(5, false);
        store.record(5, 0, &wrap(&[1; 80], false));
        store.begin(5, true);
        store.record(5, 900, &wrap(&[1; 80], false));
        assert_eq!(store.packets.len(), 2);
        // Somebody else talked meanwhile: it cannot go on, it starts again.
        store.begin(6, false);
        store.record(6, 0, &wrap(&[1; 80], false));
        store.begin(5, true);
        store.record(5, 1_800, &wrap(&[1; 80], false));
        assert_eq!((store.session, store.packets.len()), (Some(5), 1));
    }
}
