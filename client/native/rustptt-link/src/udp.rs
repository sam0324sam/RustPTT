//! The UDP voice channel: one connected socket, the OCB2-AES128 crypt state and the RX thread.
//! Moved from `mumla-native/src/udp_engine.rs`. Received Opus voice goes straight to the
//! [`VoiceSink`]; pings and floor datagrams go to the link; nothing touches Java.

use std::io::ErrorKind;
use std::net::{SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, PoisonError, RwLock, Weak};
use std::thread;
use std::time::{Duration, Instant};

use rustptt_wire::udp;

use crate::VoiceSink;
use crate::crypt::CryptState;

const UDP_BUFFER_SIZE: usize = 2048;
/// Largest plaintext [`UdpEngine::send`] takes (room for the 4-byte OCB header).
pub const MAX_PLAIN_LEN: usize = UDP_BUFFER_SIZE - 4;

/// What the RX thread hands to the link.
pub(crate) trait UdpEvents: Send + Sync {
    /// An authenticated UDP ping reply or RustPTT floor datagram (plaintext, header first).
    fn on_datagram(&self, plain: &[u8]);
    /// Decryption keeps failing: ask the server for a crypt resync.
    fn on_resync(&self);
    /// The server's port refused a datagram; the engine keeps running (see `UdpRefusal`).
    fn on_refused(&self);
    /// The socket failed; the engine has stopped.
    fn on_socket_error(&self);
}

/// When the last authenticated datagram (pong or voice) came from the server. The TX path rule
/// sends voice over UDP only while this is fresh.
struct LastRx(AtomicU64);

impl LastRx {
    const fn new() -> Self {
        Self(AtomicU64::new(0))
    }

    /// A datagram arrived `since_start` after the engine started.
    fn mark(&self, since_start: Duration) {
        // Stored as ms + 1 so that 0 means "none yet".
        let ms = u64::try_from(since_start.as_millis()).unwrap_or(u64::MAX - 1);
        self.0.store(ms.saturating_add(1), Ordering::Relaxed);
    }

    /// UDP stopped working: the last datagram proves nothing any more.
    fn clear(&self) {
        self.0.store(0, Ordering::Relaxed);
    }

    /// Milliseconds since the last datagram, or -1 if none has arrived.
    fn age_ms(&self, since_start: Duration) -> i64 {
        let stored = self.0.load(Ordering::Relaxed);
        if stored == 0 {
            return -1;
        }
        let now = u64::try_from(since_start.as_millis()).unwrap_or(u64::MAX);
        i64::try_from(now.saturating_sub(stored - 1)).unwrap_or(i64::MAX)
    }
}

/// RX counters of the crypt state, readable without its lock.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct UdpStats {
    pub good: u64,
    pub late: u64,
    pub lost: u64,
    pub decrypt_errors: u64,
}

struct Shared {
    running: AtomicBool,
    socket: UdpSocket,
    crypt: Mutex<CryptState>,
    sink: RwLock<Option<Arc<dyn VoiceSink>>>,
    events: Weak<dyn UdpEvents>,
    rx_decrypt_errors: AtomicU64,
    ui_good: AtomicU64,
    ui_late: AtomicU64,
    ui_lost: AtomicU64,
    start: Instant,
    last_rx: LastRx,
    /// A send took the socket's pending refusal; the RX thread reports it.
    refused_on_send: AtomicBool,
}

/// One UDP voice channel. Cheap to share: the TX engine sends through it from the audio
/// callback, the link from its own threads.
pub struct UdpEngine {
    shared: Arc<Shared>,
}

impl std::fmt::Debug for UdpEngine {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("UdpEngine").finish_non_exhaustive()
    }
}

impl UdpEngine {
    /// Opens a UDP socket to `remote` (the address TCP reached: a second DNS lookup could give
    /// another one) and starts its RX thread.
    pub(crate) fn connect(
        remote: SocketAddr,
        sink: Option<Arc<dyn VoiceSink>>,
        events: Weak<dyn UdpEvents>,
    ) -> std::io::Result<Arc<Self>> {
        let bind = if remote.is_ipv6() {
            "[::]:0"
        } else {
            "0.0.0.0:0"
        };
        let socket = UdpSocket::bind(bind)?;
        socket.connect(remote)?;
        socket.set_read_timeout(Some(Duration::from_millis(250)))?;
        let shared = Arc::new(Shared {
            running: AtomicBool::new(true),
            socket,
            crypt: Mutex::new(CryptState::new()),
            sink: RwLock::new(sink),
            events,
            rx_decrypt_errors: AtomicU64::new(0),
            ui_good: AtomicU64::new(0),
            ui_late: AtomicU64::new(0),
            ui_lost: AtomicU64::new(0),
            start: Instant::now(),
            last_rx: LastRx::new(),
            refused_on_send: AtomicBool::new(false),
        });
        let rx = shared.clone();
        thread::Builder::new()
            .name("RustpttUdpRx".into())
            .spawn(move || run_rx_loop(&rx))?;
        Ok(Arc::new(Self { shared }))
    }

    /// Stops the RX thread (it exits within its 250 ms read timeout). Sends fail afterwards.
    pub(crate) fn stop(&self) {
        self.shared.running.store(false, Ordering::Release);
    }

    pub fn is_running(&self) -> bool {
        self.shared.running.load(Ordering::Acquire)
    }

    fn crypt(&self) -> std::sync::MutexGuard<'_, CryptState> {
        self.shared
            .crypt
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
    }

    pub(crate) fn set_keys(&self, key: &[u8; 16], enc_iv: &[u8; 16], dec_iv: &[u8; 16]) {
        self.crypt().set_keys(key, enc_iv, dec_iv);
    }

    /// Replaces only the decrypt IV; false before keys are set.
    pub(crate) fn set_decrypt_iv(&self, dec_iv: &[u8; 16]) -> bool {
        self.crypt().set_decrypt_iv(dec_iv)
    }

    /// The current encrypt IV, once keys are set.
    pub(crate) fn encrypt_iv(&self) -> Option<[u8; 16]> {
        self.crypt().current_encrypt_iv()
    }

    pub(crate) fn set_sink(&self, sink: Option<Arc<dyn VoiceSink>>) {
        *self
            .shared
            .sink
            .write()
            .unwrap_or_else(PoisonError::into_inner) = sink;
    }

    /// Encrypts and sends one plaintext Mumble UDP packet. Allocation-free; safe to call from
    /// the audio callback.
    pub fn send(&self, plain: &[u8]) -> bool {
        if plain.is_empty() || plain.len() > MAX_PLAIN_LEN || !self.is_running() {
            return false;
        }
        let mut out = [0u8; UDP_BUFFER_SIZE];
        let Some(n) = self.crypt().encrypt(plain, &mut out) else {
            return false;
        };
        match self.shared.socket.send(&out[..n]) {
            Ok(_) => true,
            Err(e) if is_refused(&e) => {
                // The refusal of an earlier datagram; this one was not sent.
                self.shared.last_rx.clear();
                self.shared.refused_on_send.store(true, Ordering::Release);
                self.shared.socket.send(&out[..n]).is_ok()
            }
            Err(_) => false,
        }
    }

    pub fn stats(&self) -> UdpStats {
        let s = &self.shared;
        UdpStats {
            good: s.ui_good.load(Ordering::Relaxed),
            late: s.ui_late.load(Ordering::Relaxed),
            lost: s.ui_lost.load(Ordering::Relaxed),
            decrypt_errors: s.rx_decrypt_errors.load(Ordering::Relaxed),
        }
    }

    /// Milliseconds since the last authenticated datagram, or -1 if none.
    pub fn last_rx_age_ms(&self) -> i64 {
        self.shared.last_rx.age_ms(self.shared.start.elapsed())
    }
}

/// An ICMP port unreachable for a datagram sent earlier (Windows calls it a reset). The
/// socket still works; there is one such error per refused datagram.
fn is_refused(e: &std::io::Error) -> bool {
    matches!(
        e.kind(),
        ErrorKind::ConnectionRefused | ErrorKind::ConnectionReset
    )
}

fn report_refused(shared: &Shared) {
    shared.last_rx.clear();
    if let Some(ev) = shared.events.upgrade() {
        ev.on_refused();
    }
}

fn run_rx_loop(shared: &Shared) {
    let mut rx_buf = [0u8; UDP_BUFFER_SIZE];
    let mut plain_buf = [0u8; UDP_BUFFER_SIZE];
    while shared.running.load(Ordering::Acquire) {
        if shared.refused_on_send.swap(false, Ordering::AcqRel) {
            report_refused(shared);
        }
        let len = match shared.socket.recv(&mut rx_buf) {
            Ok(len) => len,
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => continue,
            Err(e) if e.kind() == ErrorKind::Interrupted => continue,
            Err(e) if is_refused(&e) => {
                report_refused(shared);
                continue;
            }
            Err(_) => {
                if shared.running.swap(false, Ordering::AcqRel)
                    && let Some(ev) = shared.events.upgrade()
                {
                    ev.on_socket_error();
                }
                break;
            }
        };
        if len < 5 {
            shared.rx_decrypt_errors.fetch_add(1, Ordering::Relaxed);
            continue;
        }
        let res = {
            let mut crypt = shared.crypt.lock().unwrap_or_else(PoisonError::into_inner);
            let res = crypt.decrypt(&rx_buf[..len], &mut plain_buf);
            shared
                .ui_good
                .store(u64::from(crypt.ui_good), Ordering::Relaxed);
            shared
                .ui_late
                .store(u64::from(crypt.ui_late), Ordering::Relaxed);
            shared
                .ui_lost
                .store(u64::from(crypt.ui_lost), Ordering::Relaxed);
            res
        };
        match res {
            Ok(plain_len) if plain_len > 0 => {
                shared.last_rx.mark(shared.start.elapsed());
                let plain = &plain_buf[..plain_len];
                match udp::packet_type(plain) {
                    Some(udp::TYPE_PING | udp::TYPE_FLOOR) => {
                        if let Some(ev) = shared.events.upgrade() {
                            ev.on_datagram(plain);
                        }
                    }
                    Some(udp::TYPE_OPUS) => {
                        let sink = shared
                            .sink
                            .read()
                            .unwrap_or_else(PoisonError::into_inner)
                            .clone();
                        if let Some(sink) = sink {
                            sink.push_voice(plain);
                        }
                    }
                    _ => {}
                }
            }
            Ok(_) => {}
            Err(should_resync) => {
                shared.rx_decrypt_errors.fetch_add(1, Ordering::Relaxed);
                if should_resync && let Some(ev) = shared.events.upgrade() {
                    ev.on_resync();
                }
            }
        }
    }
    shared.running.store(false, Ordering::Release);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn last_rx_age_is_unknown_until_a_datagram_arrives() {
        let last = LastRx::new();
        assert_eq!(last.age_ms(Duration::from_millis(5_000)), -1);
        last.mark(Duration::ZERO);
        assert_eq!(last.age_ms(Duration::from_millis(1_200)), 1_200);
        last.mark(Duration::from_millis(3_000));
        assert_eq!(last.age_ms(Duration::from_millis(3_000)), 0);
        assert_eq!(last.age_ms(Duration::from_millis(5_500)), 2_500);
    }
}
