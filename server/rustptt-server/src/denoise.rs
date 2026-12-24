//! Server-side DPDFNet denoising (build feature `denoise`), ported from the C++ server's
//! sharded worker pool:
//!
//! - One worker thread per shard; a speaker always maps to the same shard, so its packets stay in
//!   order and its denoise state needs no lock.
//! - Bounded queue per shard: when full, the oldest non-final packet is dropped, so latency never
//!   snowballs and the network tasks never block.
//! - The model graph is loaded once (~0.1 s) and shared; a new speaker only allocates its own
//!   Opus codecs and recurrent state.
//! - Short upload gaps are filled just before the packet that reveals them, except while the queue
//!   is backed up: rebuilding audio costs as much as denoising a received packet.
//! - The duplicate/stale guard, 1.5 s utterance reset, model-state reset and the 100 ms CPU-debt
//!   bypass live in rustptt-denoise.

use std::collections::hash_map::Entry;
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex};
use std::thread::JoinHandle;

use rustptt_denoise::{DenoiseConfig, Model, Outcome, Speaker, MAX_OPUS_PACKET};
use tracing::{debug, info, warn};

pub use crate::server::DenoiseCounts;
use crate::client::Client;
use rustptt_wire::udp;
use crate::voice_out::VoiceOut;

const MAX_SHARD_QUEUE: usize = 64;
/// With this many tasks waiting, upload gaps are left missing.
const FILL_GAPS_BELOW: usize = MAX_SHARD_QUEUE / 2;

enum Task {
    Voice { sender: u32, packet: Vec<u8>, last: bool, receivers: Vec<Arc<Client>> },
    EndUtterance(u32),
    Forget(u32),
}

impl Task {
    /// Only non-final voice packets may be dropped under overload: losing a final packet would
    /// leave receivers showing the speaker as talking and the speaker's state mid-utterance.
    fn droppable(&self) -> bool {
        matches!(self, Task::Voice { last: false, .. })
    }
}

#[derive(Default)]
struct Queue {
    tasks: VecDeque<Task>,
    stopping: bool,
}

#[derive(Default)]
struct Shard {
    queue: Mutex<Queue>,
    ready: Condvar,
}

/// Running totals; `take_counts` hands out the part since its previous call.
#[derive(Default)]
struct Counters {
    processed: AtomicU64,
    bypassed: AtomicU64,
    passthrough: AtomicU64,
    overload_dropped: AtomicU64,
    filled_fec: AtomicU64,
    filled_plc: AtomicU64,
    gap_blank: AtomicU64,
}

pub struct DenoisePool {
    shards: Vec<Arc<Shard>>,
    workers: Vec<JoinHandle<()>>,
    counters: Arc<Counters>,
}

impl DenoisePool {
    /// Starts `workers` threads (0 = CPU count clamped to 2..=16) on the shared model (loaded by
    /// the first, ~0.1 s) and blocks until all are ready. Fails if the model fails to load.
    pub fn start(cfg: DenoiseConfig, workers: usize, out: Arc<VoiceOut>) -> Result<Self, String> {
        let n = match workers {
            0 => std::thread::available_parallelism().map_or(2, |n| n.get()).clamp(2, 16),
            n => n,
        };
        let (ready_tx, ready_rx) = mpsc::channel::<Result<(), String>>();
        let mut pool = Self { shards: Vec::with_capacity(n), workers: Vec::with_capacity(n), counters: Arc::default() };
        for i in 0..n {
            let shard = Arc::new(Shard::default());
            pool.shards.push(shard.clone());
            let (out, ready_tx, counters) = (out.clone(), ready_tx.clone(), pool.counters.clone());
            let handle = std::thread::Builder::new()
                .name(format!("denoise-{i}"))
                .spawn(move || match Model::new(cfg) {
                    Ok(model) => {
                        let _ = ready_tx.send(Ok(()));
                        drop(ready_tx);
                        run(&shard, &model, &out, &counters);
                    }
                    Err(e) => {
                        let _ = ready_tx.send(Err(e));
                    }
                })
                .map_err(|e| format!("spawning denoise worker: {e}"))?;
            pool.workers.push(handle);
        }
        drop(ready_tx);
        for _ in 0..n {
            ready_rx.recv().map_err(|_| "denoise worker exited during startup".to_string())??;
        }
        info!(
            workers = n,
            bitrate = cfg.bitrate,
            "denoise: DPDFNet loaded"
        );
        Ok(pool)
    }

    /// Packets handled and dropped since the previous call.
    pub fn take_counts(&self) -> DenoiseCounts {
        let c = &self.counters;
        DenoiseCounts {
            processed: c.processed.swap(0, Ordering::Relaxed),
            bypassed: c.bypassed.swap(0, Ordering::Relaxed),
            passthrough: c.passthrough.swap(0, Ordering::Relaxed),
            overload_dropped: c.overload_dropped.swap(0, Ordering::Relaxed),
            filled_fec: c.filled_fec.swap(0, Ordering::Relaxed),
            filled_plc: c.filled_plc.swap(0, Ordering::Relaxed),
            gap_blank: c.gap_blank.swap(0, Ordering::Relaxed),
        }
    }

    /// Queues one client voice packet (legacy format, decrypted) for denoising and delivery.
    pub fn submit(&self, sender: u32, packet: Vec<u8>, last: bool, receivers: Vec<Arc<Client>>) {
        self.push(sender, Task::Voice { sender, packet, last, receivers });
    }

    /// The speaker's utterance ended without being denoised (nobody was listening).
    pub fn end_utterance(&self, session: u32) {
        self.push(session, Task::EndUtterance(session));
    }

    /// The speaker disconnected: free its state.
    pub fn forget(&self, session: u32) {
        self.push(session, Task::Forget(session));
    }

    fn push(&self, session: u32, task: Task) {
        let shard = &self.shards[session as usize % self.shards.len()];
        let mut q = shard.queue.lock().unwrap();
        if q.stopping {
            return;
        }
        while q.tasks.len() >= MAX_SHARD_QUEUE {
            let Some(i) = q.tasks.iter().position(Task::droppable) else { break };
            q.tasks.remove(i);
            self.counters.overload_dropped.fetch_add(1, Ordering::Relaxed);
            debug!(session, "denoise: shard overloaded, dropped oldest voice packet");
        }
        q.tasks.push_back(task);
        drop(q);
        shard.ready.notify_one();
    }
}

impl Drop for DenoisePool {
    fn drop(&mut self) {
        for shard in &self.shards {
            shard.queue.lock().unwrap().stopping = true;
            shard.ready.notify_one();
        }
        for worker in self.workers.drain(..) {
            let _ = worker.join();
        }
    }
}

fn run(shard: &Shard, model: &Model, voice_out: &VoiceOut, counters: &Counters) {
    let mut speakers: HashMap<u32, Speaker> = HashMap::new();
    let mut out = vec![0u8; MAX_OPUS_PACKET];
    loop {
        let (task, waiting) = {
            let mut q = shard.queue.lock().unwrap();
            loop {
                if q.stopping {
                    return;
                }
                if let Some(t) = q.tasks.pop_front() {
                    break (t, q.tasks.len());
                }
                q = shard.ready.wait(q).unwrap();
            }
        };
        match task {
            Task::EndUtterance(session) => {
                if let Some(s) = speakers.get_mut(&session) {
                    s.reset_utterance();
                }
            }
            Task::Forget(session) => {
                speakers.remove(&session);
            }
            Task::Voice { sender, packet, last, receivers } => {
                denoise_packet(model, &mut speakers, counters, sender, &packet, waiting < FILL_GAPS_BELOW, &mut out, |pkt, last| {
                    let relayed = udp::relay(pkt, 0, sender);
                    for r in receivers.iter().filter(|r| !r.cancel.is_cancelled()) {
                        voice_out.deliver(r, &relayed, last);
                    }
                });
                if last {
                    if let (Some(s), Some(p)) = (speakers.get_mut(&sender), udp::parse_opus(&packet)) {
                        s.end_utterance(p.seq);
                    }
                }
            }
        }
    }
}

/// Handles one client voice packet; `forward` gets each packet to relay, in order, and whether it
/// is the utterance's final one. First come packets rebuilt for a short upload gap (if
/// `fill_gaps`), then the denoised packet; or the original one (an empty final packet,
/// undecodable audio, or no speaker state); or nothing for a duplicate or stale packet.
#[allow(clippy::too_many_arguments)]
fn denoise_packet(
    model: &Model,
    speakers: &mut HashMap<u32, Speaker>,
    counters: &Counters,
    sender: u32,
    packet: &[u8],
    fill_gaps: bool,
    out: &mut [u8],
    mut forward: impl FnMut(&[u8], bool),
) {
    let Some(p) = udp::parse_opus(packet) else { return forward(packet, false) };
    let speaker = match speakers.entry(sender) {
        Entry::Occupied(e) => e.into_mut(),
        Entry::Vacant(_) if p.opus.is_empty() => return forward(packet, p.terminator),
        Entry::Vacant(e) => match model.speaker() {
            Ok(s) => e.insert(s),
            Err(err) => {
                warn!(session = sender, "denoise: speaker init failed, relaying raw: {err}");
                return forward(packet, p.terminator);
            }
        },
    };
    if fill_gaps {
        let fill = speaker.fill_gap(p.seq, p.opus, out, |seq, opus| {
            forward(&udp::build_opus(p.target, seq, opus, false), false);
        });
        counters.filled_fec.fetch_add(fill.fec.into(), Ordering::Relaxed);
        counters.filled_plc.fetch_add(fill.plc.into(), Ordering::Relaxed);
        counters.gap_blank.fetch_add(fill.blank.into(), Ordering::Relaxed);
    }
    if p.opus.is_empty() {
        return forward(packet, p.terminator);
    }
    let bypassed_before = speaker.bypassed_packets();
    match speaker.process(p.seq, p.opus, out) {
        Outcome::Encoded(n) => {
            counters.processed.fetch_add(1, Ordering::Relaxed);
            // Approximate: a packet whose utterance reset inside `process` is not counted.
            if speaker.bypassed_packets() > bypassed_before {
                counters.bypassed.fetch_add(1, Ordering::Relaxed);
            }
            forward(&udp::replace_opus(&p, &out[..n]), p.terminator);
        }
        Outcome::Drop => {}
        Outcome::Passthrough => {
            counters.passthrough.fetch_add(1, Ordering::Relaxed);
            forward(packet, p.terminator);
        }
    }
}
