//! One connected client: its send paths, UDP state and the bounded outgoing queue that keeps
//! a slow reader from building a backlog (control frames over the cap disconnect it, voice
//! over its budget is dropped).

use bytes::Bytes;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, OwnedSemaphorePermit, Semaphore};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use crate::crypt::CryptState;
use crate::guard::{LogGate, PreAuthGuard, LOG_GATE_EVERY};

/// Voice goes to a receiver over UDP only if a valid UDP datagram from that receiver arrived
/// this recently; otherwise over the TCP tunnel, which cannot silently lose a whole spurt.
pub const UDP_PROOF: Duration = Duration::from_secs(5);
/// Outgoing queue depth per client. Control messages that do not fit disconnect the client
/// (it is not reading); voice that does not fit, or is over the voice budget, is dropped.
pub const OUT_QUEUE: usize = 1024;
/// Control bytes (`Out::Frame`) that may wait in one client's queue. A client over this is not
/// reading and is disconnected. Bulk frames (OTA, map snapshots) and voice are not counted.
/// Location `UPDATE`s are control frames and can each carry up to a day's track (~70 KB) after
/// an outage, so a stalled phone would hit this only with ~30 radios replaying full days at once.
pub const OUT_QUEUE_MAX_BYTES: usize = 2 * 1024 * 1024;

/// Bulk frames (OTA data, map snapshots) that may sit in one client's queue at the same time.
pub const BULK_PERMITS: usize = 2;

/// TCP-tunnelled voice frames that may wait in one client's queue (about 500 ms of 20 ms Opus).
/// More are dropped, so a slow link never builds a backlog of stale voice.
pub const VOICE_QUEUE_MAX_FRAMES: usize = 25;
/// TCP-tunnelled voice bytes that may wait in one client's queue; whichever budget fills first
/// drops the frame.
pub const VOICE_QUEUE_MAX_BYTES: usize = 64 * 1024;
/// A queued voice frame older than this when the writer reaches it is skipped, not written.
pub const VOICE_MAX_AGE: Duration = Duration::from_secs(1);

pub enum Out {
    /// A control frame, counted toward `OUT_QUEUE_MAX_BYTES` until the writer takes it.
    Frame(Bytes),
    /// A voice frame over the TCP tunnel and the time it was queued. Counted toward the voice
    /// budget (`VOICE_QUEUE_MAX_FRAMES` / `VOICE_QUEUE_MAX_BYTES`) until the writer takes it,
    /// never toward the control cap; skipped by the writer once older than `VOICE_MAX_AGE`.
    Voice(Bytes, Instant),
    /// A bulk frame; the writer drops the permit once the frame is written.
    Bulk(Bytes, OwnedSemaphorePermit),
    Close,
}

/// Byte accounting for one client's outgoing queue, shared by the client handle and its writer.
#[derive(Default)]
pub struct OutQueue {
    ctrl: AtomicUsize,
    /// Queued voice: frame count in the high 32 bits, bytes in the low 32 bits, so one
    /// compare-and-swap checks both budgets.
    voice: AtomicU64,
    voice_dropped: AtomicU64,
    /// `voice_dropped` as of the last `voice_dropped_delta` call.
    voice_dropped_reported: AtomicU64,
}

impl OutQueue {
    /// Control bytes queued and not yet taken by the writer.
    pub fn ctrl_bytes(&self) -> usize {
        self.ctrl.load(Ordering::Acquire)
    }

    /// Voice frames dropped so far because the queue was full, the voice budget was used up, or
    /// the frame was too old when the writer reached it. Frames sent to an already-closed
    /// connection are not counted: nothing was lost that the connection could still have played.
    pub fn voice_dropped(&self) -> u64 {
        self.voice_dropped.load(Ordering::Relaxed)
    }

    /// Voice frames dropped since the previous call (the status line's per-user numbers).
    pub fn voice_dropped_delta(&self) -> u64 {
        let now = self.voice_dropped.load(Ordering::Relaxed);
        now.saturating_sub(self.voice_dropped_reported.swap(now, Ordering::Relaxed))
    }

    /// The writer calls this for every item it receives, before writing it.
    pub(crate) fn dequeued(&self, out: &Out) {
        match out {
            Out::Frame(f) => self.release(f.len()),
            Out::Voice(f, _) => self.release_voice(f.len()),
            Out::Bulk(..) | Out::Close => {}
        }
    }

    /// Reserves one frame of `len` bytes against the voice budget; false if either budget
    /// would be exceeded.
    pub(crate) fn reserve_voice(&self, len: usize) -> bool {
        let len = len as u64;
        let mut cur = self.voice.load(Ordering::Acquire);
        loop {
            let (frames, bytes) = (cur >> 32, cur & u64::from(u32::MAX));
            if frames + 1 > VOICE_QUEUE_MAX_FRAMES as u64 || bytes + len > VOICE_QUEUE_MAX_BYTES as u64 {
                return false;
            }
            let next = ((frames + 1) << 32) | (bytes + len);
            match self.voice.compare_exchange_weak(cur, next, Ordering::AcqRel, Ordering::Acquire) {
                Ok(_) => return true,
                Err(actual) => cur = actual,
            }
        }
    }

    fn release_voice(&self, len: usize) {
        let len = len as u64;
        let mut cur = self.voice.load(Ordering::Acquire);
        loop {
            let (frames, bytes) = (cur >> 32, cur & u64::from(u32::MAX));
            debug_assert!(frames >= 1 && bytes >= len, "voice released ({len} B) exceeds that queued ({frames}, {bytes} B)");
            // Saturating, like the control count.
            let next = (frames.saturating_sub(1) << 32) | bytes.saturating_sub(len);
            match self.voice.compare_exchange_weak(cur, next, Ordering::AcqRel, Ordering::Acquire) {
                Ok(_) => return,
                Err(actual) => cur = actual,
            }
        }
    }

    pub(crate) fn count_voice_drop(&self) {
        self.voice_dropped.fetch_add(1, Ordering::Relaxed);
    }

    /// Adds `len` control bytes; returns the new total.
    fn reserve(&self, len: usize) -> usize {
        self.ctrl.fetch_add(len, Ordering::AcqRel) + len
    }

    fn release(&self, len: usize) {
        // Saturating, so an accounting slip can never wrap into a huge backlog.
        let mut cur = self.ctrl.load(Ordering::Acquire);
        debug_assert!(cur >= len, "control bytes released ({len}) exceed those queued ({cur})");
        while let Err(actual) =
            self.ctrl.compare_exchange_weak(cur, cur.saturating_sub(len), Ordering::AcqRel, Ordering::Acquire)
        {
            cur = actual;
        }
    }
}

/// Connection-level handle shared between the connection task, the UDP loop and the router.
pub struct Client {
    pub session: u32,
    pub peer: SocketAddr,
    pub cert_hash: String,
    tx: mpsc::Sender<Out>,
    bulk: Arc<Semaphore>,
    pub cancel: CancellationToken,
    /// The running OTA download, if any (one per connection).
    ota_task: Mutex<Option<tokio::task::AbortHandle>>,
    pub crypt: Mutex<CryptState>,
    pub udp_addr: Mutex<Option<SocketAddr>>,
    /// The client uses UDP (true) or tunnels its voice over TCP (false).
    pub udp_active: AtomicBool,
    pub connected_at: Instant,
    /// Last valid UDP datagram from this client, in ms since `connected_at` (`u64::MAX`: never).
    last_udp_rx_ms: AtomicU64,
    last_activity_ms: AtomicU64,
    /// This connection's per-IP pre-auth slot, held until it authenticates or becomes a probe.
    pub(crate) preauth: Mutex<Option<PreAuthGuard>>,
    pub(crate) queue: Arc<OutQueue>,
    /// The task sending the latest map snapshot, if any (one per connection).
    snapshot_task: Mutex<Option<tokio::task::AbortHandle>>,
    /// Times the voice path flipped between UDP and the TCP tunnel.
    path_switches: AtomicU64,
    /// Crypt resyncs, whether the server asked or the client sent its nonce.
    resyncs: AtomicU64,
    path_gate: Mutex<LogGate>,
    resync_gate: Mutex<LogGate>,
}

impl Client {
    pub fn new(session: u32, peer: SocketAddr, cert_hash: String, tx: mpsc::Sender<Out>, epoch: Instant) -> Self {
        let now = Instant::now();
        Self {
            session,
            peer,
            cert_hash,
            tx,
            bulk: Arc::new(Semaphore::new(BULK_PERMITS)),
            cancel: CancellationToken::new(),
            ota_task: Mutex::new(None),
            crypt: Mutex::new(CryptState::new_random()),
            udp_addr: Mutex::new(None),
            udp_active: AtomicBool::new(false),
            connected_at: now,
            last_udp_rx_ms: AtomicU64::new(u64::MAX),
            last_activity_ms: AtomicU64::new(now.duration_since(epoch).as_millis() as u64),
            preauth: Mutex::new(None),
            queue: Arc::new(OutQueue::default()),
            snapshot_task: Mutex::new(None),
            path_switches: AtomicU64::new(0),
            resyncs: AtomicU64::new(0),
            path_gate: Mutex::new(LogGate::default()),
            resync_gate: Mutex::new(LogGate::default()),
        }
    }

    /// Chooses the voice path (UDP when `on`, else the TCP tunnel). True if that changed it; a
    /// change is counted and logged (at most one line per `LOG_GATE_EVERY`).
    pub fn set_udp_active(&self, on: bool) -> bool {
        if self.udp_active.swap(on, Ordering::Relaxed) == on {
            return false;
        }
        self.path_switches.fetch_add(1, Ordering::Relaxed);
        let allowed =
            self.path_gate.lock().unwrap_or_else(PoisonError::into_inner).allow(Instant::now(), LOG_GATE_EVERY);
        if let Some(suppressed) = allowed {
            let path = if on { "udp" } else { "tcp" };
            info!(session = self.session, peer = %self.peer, path, suppressed, "voice path switched");
        }
        true
    }

    /// A valid UDP datagram from this client just arrived: proof that its UDP works.
    pub fn note_udp_rx(&self) {
        self.last_udp_rx_ms.store(self.connected_at.elapsed().as_millis() as u64, Ordering::Relaxed);
    }

    /// True if a valid UDP datagram from this client arrived within [`UDP_PROOF`].
    pub fn udp_proven(&self) -> bool {
        let last = self.last_udp_rx_ms.load(Ordering::Relaxed);
        last != u64::MAX
            && (self.connected_at.elapsed().as_millis() as u64).saturating_sub(last) <= UDP_PROOF.as_millis() as u64
    }

    /// Where to send this client's voice over UDP: its UDP address, if it uses UDP and its UDP
    /// is proven; `None` means the TCP tunnel.
    pub fn udp_target(&self) -> Option<SocketAddr> {
        if !self.udp_active.load(Ordering::Relaxed) || !self.udp_proven() {
            return None;
        }
        *self.udp_addr.lock().unwrap()
    }

    /// Counts a crypt resync (`by_server`: the server asked the client to resync).
    pub fn note_resync(&self, by_server: bool) {
        self.resyncs.fetch_add(1, Ordering::Relaxed);
        let allowed =
            self.resync_gate.lock().unwrap_or_else(PoisonError::into_inner).allow(Instant::now(), LOG_GATE_EVERY);
        if let Some(suppressed) = allowed {
            let by = if by_server { "server" } else { "client" };
            info!(session = self.session, by, suppressed, "crypt resync");
        }
    }

    pub fn path_switches(&self) -> u64 {
        self.path_switches.load(Ordering::Relaxed)
    }

    pub fn resyncs(&self) -> u64 {
        self.resyncs.load(Ordering::Relaxed)
    }

    /// The byte accounting this client's writer must update (`OutQueue::dequeued`).
    pub fn queue(&self) -> Arc<OutQueue> {
        self.queue.clone()
    }

    /// Frees the per-IP pre-auth slot (the connection left `Pending`, or is closing).
    pub fn release_preauth(&self) {
        let guard = self.preauth.lock().unwrap_or_else(PoisonError::into_inner).take();
        drop(guard);
    }

    /// Queues a control frame. A client whose queue is full, or whose queued control frames
    /// would exceed `OUT_QUEUE_MAX_BYTES`, is not reading and is disconnected.
    pub fn send(&self, frame: Bytes) {
        let len = frame.len();
        // Counted before the send: the writer may take the frame (and subtract it) at once.
        let queued_bytes = self.queue.reserve(len);
        if queued_bytes > OUT_QUEUE_MAX_BYTES {
            self.queue.release(len);
            // Broadcasts may still reach it before it unregisters: warn once.
            if !self.cancel.is_cancelled() {
                warn!(session = self.session, queued_bytes, "outgoing control backlog over 2 MiB, disconnecting");
                self.cancel.cancel();
            }
            return;
        }
        if let Err(e) = self.tx.try_send(Out::Frame(frame)) {
            self.queue.release(len);
            if matches!(e, mpsc::error::TrySendError::Full(_)) && !self.cancel.is_cancelled() {
                warn!(session = self.session, "outgoing queue full, disconnecting");
                self.cancel.cancel();
            }
        }
    }

    /// Queues a bulk frame, waiting for room instead of disconnecting a slow client. At most
    /// `BULK_PERMITS` bulk frames are outstanding (queued or being written) per connection, so
    /// bulk data never builds a deep queue ahead of voice. Returns false once the connection is
    /// closed or cancelled.
    pub async fn send_wait(&self, frame: Bytes) -> bool {
        let Some(permit) = self.until_cancelled(self.bulk.clone().acquire_owned()).await else { return false };
        let Ok(permit) = permit else { return false };
        matches!(self.until_cancelled(self.tx.send(Out::Bulk(frame, permit))).await, Some(Ok(())))
    }

    async fn until_cancelled<F: std::future::Future>(&self, f: F) -> Option<F::Output> {
        tokio::select! {
            biased;
            _ = self.cancel.cancelled() => None,
            r = f => Some(r),
        }
    }

    /// Makes `handle` the connection's OTA download, aborting the previous one.
    pub fn set_ota_task(&self, handle: tokio::task::AbortHandle) {
        let old = self.ota_task.lock().unwrap_or_else(PoisonError::into_inner).replace(handle);
        if let Some(old) = old {
            old.abort();
        }
    }

    pub fn abort_ota(&self) {
        if let Some(old) = self.ota_task.lock().unwrap_or_else(PoisonError::into_inner).take() {
            old.abort();
        }
    }

    /// Makes `h` the connection's map snapshot sender, aborting the previous one.
    pub fn set_snapshot_task(&self, h: tokio::task::AbortHandle) {
        let old = self.snapshot_task.lock().unwrap_or_else(PoisonError::into_inner).replace(h);
        if let Some(old) = old {
            old.abort();
        }
    }

    pub fn abort_snapshot(&self) {
        if let Some(old) = self.snapshot_task.lock().unwrap_or_else(PoisonError::into_inner).take() {
            old.abort();
        }
    }

    /// Queues a voice frame over TCP. True if it was queued; false if it was dropped because
    /// the voice budget is used up, the queue is full or the connection is gone. Voice never
    /// disconnects a client.
    pub fn send_voice(&self, frame: Bytes) -> bool {
        let len = frame.len();
        // Reserved before the send: the writer may take the frame (and release it) at once.
        if self.queue.reserve_voice(len) {
            match self.tx.try_send(Out::Voice(frame, Instant::now())) {
                Ok(()) => return true,
                Err(e) => {
                    self.queue.release_voice(len);
                    // A closed connection is going away, not dropping voice.
                    if matches!(e, mpsc::error::TrySendError::Closed(_)) {
                        return false;
                    }
                }
            }
        }
        self.queue.count_voice_drop();
        false
    }

    pub fn close(&self) {
        let _ = self.tx.try_send(Out::Close);
    }

    pub fn touch(&self, epoch: Instant) {
        self.last_activity_ms.store(epoch.elapsed().as_millis() as u64, Ordering::Relaxed);
    }

    pub fn idle_ms(&self, epoch: Instant) -> u64 {
        (epoch.elapsed().as_millis() as u64).saturating_sub(self.last_activity_ms.load(Ordering::Relaxed))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn client(cap: usize) -> (Client, mpsc::Receiver<Out>) {
        let (tx, rx) = mpsc::channel(cap);
        (Client::new(1, "127.0.0.1:1".parse().unwrap(), String::new(), tx, Instant::now()), rx)
    }

    #[tokio::test]
    async fn send_wait_returns_false_when_connection_is_gone() {
        let (c, rx) = client(4);
        assert!(c.send_wait(Bytes::from_static(b"a")).await);
        drop(rx);
        assert!(!c.send_wait(Bytes::from_static(b"b")).await);
    }

    #[tokio::test]
    async fn send_wait_returns_false_when_cancelled_while_waiting() {
        let (c, _rx) = client(4);
        assert!(c.send_wait(Bytes::from_static(b"a")).await);
        assert!(c.send_wait(Bytes::from_static(b"b")).await);
        let c = Arc::new(c);
        let c2 = c.clone();
        let t = tokio::spawn(async move { c2.send_wait(Bytes::from_static(b"c")).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(!t.is_finished());
        c.cancel.cancel();
        assert!(!t.await.unwrap());
    }

    #[tokio::test]
    async fn at_most_two_bulk_frames_outstanding_and_queue_full_does_not_disconnect() {
        let (c, mut rx) = client(1);
        let c = Arc::new(c);
        assert!(c.send_wait(Bytes::from_static(b"1")).await);
        let c2 = c.clone();
        // Queue (capacity 1) is full; the second frame waits for room, not for a permit.
        let t2 = tokio::spawn(async move { c2.send_wait(Bytes::from_static(b"2")).await });
        let c3 = c.clone();
        let t3 = tokio::spawn(async move { c3.send_wait(Bytes::from_static(b"3")).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(!t2.is_finished() && !t3.is_finished());
        let Some(Out::Bulk(f, p1)) = rx.recv().await else { panic!("expected a bulk frame") };
        assert_eq!(&f[..], b"1");
        // Frame 1's permit is still held (not yet written), so only frame 2 can be queued.
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(t2.is_finished() ^ t3.is_finished(), "exactly one more frame fits in the queue");
        assert_eq!(c.bulk.available_permits(), 0);
        drop(p1);
        let Some(Out::Bulk(_, p2)) = rx.recv().await else { panic!("expected a bulk frame") };
        drop(p2);
        let Some(Out::Bulk(_, _p3)) = rx.recv().await else { panic!("expected a bulk frame") };
        assert!(t2.await.unwrap() && t3.await.unwrap());
        assert!(!c.cancel.is_cancelled(), "a full queue must not disconnect the client");
    }

    #[tokio::test]
    async fn control_backlog_over_cap_disconnects() {
        let (c, _rx) = client(1024);
        let mib = Bytes::from(vec![0u8; 1024 * 1024]);
        c.send(mib.clone());
        c.send(mib.clone());
        assert!(!c.cancel.is_cancelled(), "exactly 2 MiB is allowed");
        assert_eq!(c.queue().ctrl_bytes(), OUT_QUEUE_MAX_BYTES);
        c.send(mib);
        assert!(c.cancel.is_cancelled());
        assert_eq!(c.queue().ctrl_bytes(), OUT_QUEUE_MAX_BYTES, "the refused frame is not counted");
    }

    #[tokio::test]
    async fn bulk_frames_do_not_count_toward_control_cap() {
        let (c, _rx) = client(1024);
        let big = Bytes::from(vec![0u8; 1536 * 1024]);
        assert!(c.send_wait(big.clone()).await);
        assert!(c.send_wait(big).await);
        let small = Bytes::from_static(b"small control frame");
        c.send(small.clone());
        assert!(!c.cancel.is_cancelled());
        assert_eq!(c.queue().ctrl_bytes(), small.len());
    }

    #[tokio::test]
    async fn voice_frames_do_not_count_toward_control_cap() {
        let (c, mut rx) = client(1024);
        c.send_voice(Bytes::from_static(b"voice"));
        assert_eq!(c.queue().ctrl_bytes(), 0);
        let out = rx.recv().await.unwrap();
        c.queue().dequeued(&out);
        assert_eq!(c.queue().ctrl_bytes(), 0);
    }

    #[tokio::test]
    async fn voice_beyond_frame_budget_is_dropped_without_disconnect() {
        let (c, mut rx) = client(1024);
        for _ in 0..30 {
            c.send_voice(Bytes::from_static(&[0u8; 100]));
        }
        let mut n = 0;
        while let Ok(Out::Voice(..)) = rx.try_recv() {
            n += 1;
        }
        assert_eq!((n, c.queue().voice_dropped(), c.cancel.is_cancelled()), (25, 5, false));
    }

    #[tokio::test]
    async fn voice_beyond_byte_budget_is_dropped() {
        let (c, mut rx) = client(1024);
        let frame = Bytes::from(vec![0u8; 30 * 1024]);
        assert!(c.send_voice(frame.clone()));
        assert!(c.send_voice(frame.clone()));
        assert!(!c.send_voice(frame), "a third 30 KiB frame exceeds the 64 KiB voice budget");
        let mut n = 0;
        while let Ok(Out::Voice(..)) = rx.try_recv() {
            n += 1;
        }
        assert_eq!((n, c.queue().voice_dropped(), c.cancel.is_cancelled()), (2, 1, false));
    }

    #[tokio::test]
    async fn voice_budget_is_released_when_the_writer_takes_a_frame() {
        let (c, mut rx) = client(1024);
        for _ in 0..VOICE_QUEUE_MAX_FRAMES {
            assert!(c.send_voice(Bytes::from_static(&[0u8; 100])));
        }
        assert!(!c.send_voice(Bytes::from_static(&[0u8; 100])));
        let out = rx.recv().await.unwrap();
        c.queue().dequeued(&out);
        assert!(c.send_voice(Bytes::from_static(&[0u8; 100])), "one frame taken frees one slot");
        assert_eq!(c.queue().voice_dropped(), 1);
    }

    #[tokio::test]
    async fn voice_to_a_closed_connection_is_released_but_not_counted_as_dropped() {
        let (c, rx) = client(1024);
        drop(rx);
        for _ in 0..VOICE_QUEUE_MAX_FRAMES + 5 {
            assert!(!c.send_voice(Bytes::from_static(&[0u8; 100])));
        }
        assert_eq!(c.queue().voice_dropped(), 0);
        assert!(!c.cancel.is_cancelled());
    }

    #[tokio::test]
    async fn voice_dropped_delta_is_the_drops_since_the_previous_call() {
        let (c, _rx) = client(1024);
        for _ in 0..VOICE_QUEUE_MAX_FRAMES + 3 {
            c.send_voice(Bytes::from_static(&[0u8; 100]));
        }
        assert_eq!(c.queue().voice_dropped_delta(), 3);
        assert_eq!(c.queue().voice_dropped_delta(), 0);
        c.send_voice(Bytes::from_static(&[0u8; 100]));
        assert_eq!((c.queue().voice_dropped_delta(), c.queue().voice_dropped()), (1, 4));
    }

    #[tokio::test]
    async fn set_udp_active_reports_only_transitions() {
        let (c, _rx) = client(1024);
        assert!(c.set_udp_active(true));
        assert!(!c.set_udp_active(true));
        assert!(c.set_udp_active(false));
        assert!(!c.set_udp_active(false));
        assert_eq!(c.path_switches(), 2);
    }

    #[tokio::test]
    async fn note_resync_counts_every_resync() {
        let (c, _rx) = client(1024);
        c.note_resync(true);
        c.note_resync(false);
        assert_eq!(c.resyncs(), 2);
    }

    #[tokio::test]
    async fn queued_voice_never_causes_a_control_disconnect() {
        let (c, mut rx) = client(26);
        for _ in 0..40 {
            c.send_voice(Bytes::from_static(&[0u8; 100]));
        }
        let control = Bytes::from_static(b"control frame");
        c.send(control.clone());
        assert!(!c.cancel.is_cancelled());
        let mut found = false;
        while let Ok(out) = rx.try_recv() {
            if let Out::Frame(f) = out {
                found |= f == control;
            }
        }
        assert!(found, "the control frame must be queued behind the voice");
        assert_eq!(c.queue().voice_dropped(), 15);
    }

    #[tokio::test]
    async fn writer_releases_control_budget_as_it_writes() {
        use tokio::io::AsyncReadExt;
        let (c, rx) = client(1024);
        let (ours, mut peer) = tokio::io::duplex(64 * 1024);
        let writer = crate::net::spawn_writer(ours, rx, c.queue());
        let mib = Bytes::from(vec![7u8; 1024 * 1024]);
        c.send(mib.clone());
        c.send(mib.clone());
        let mut got = vec![0u8; 2 * 1024 * 1024];
        tokio::time::timeout(Duration::from_secs(10), peer.read_exact(&mut got)).await.unwrap().unwrap();
        assert!(got.iter().all(|&b| b == 7));
        assert_eq!(c.queue().ctrl_bytes(), 0);
        // Without the writer's release this would make 3 MiB and disconnect.
        c.send(mib);
        assert!(!c.cancel.is_cancelled());
        writer.abort();
    }

    #[tokio::test]
    async fn new_snapshot_task_aborts_the_previous_one() {
        let (c, _rx) = client(4);
        let first = tokio::spawn(std::future::pending::<()>());
        c.set_snapshot_task(first.abort_handle());
        let second = tokio::spawn(std::future::pending::<()>());
        c.set_snapshot_task(second.abort_handle());
        assert!(first.await.unwrap_err().is_cancelled());
        c.abort_snapshot();
        assert!(second.await.unwrap_err().is_cancelled());
    }
}
