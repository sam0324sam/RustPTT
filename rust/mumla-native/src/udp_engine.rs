//! Pure-Rust native UDP socket + OCB-AES128 RX/TX engine.
//! Receives encrypted Mumble UDP packets directly on a native OS thread, decrypts via
//! `OcbAes128Cipher`, parses Mumble Varint headers, and pushes Opus voice frames straight
//! into `RxMixerEngine` without touching the Java heap or main thread.

use std::collections::VecDeque;
use std::io::ErrorKind;
use std::net::{ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JLongArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong};
use mumla_audio::parse_mumble_varint;
use ocb_aes128_rs::ocb::{AES_BLOCK_SIZE, OcbAes128Cipher};

use crate::jni_realtime::push_rx_mixer_packet;
use crate::jni_support::GenTable;

const UDP_BUFFER_SIZE: usize = 2048;
const EVENT_PING: i32 = 1;
/// UDP header type of a RustPTT floor message: header byte `5 << 5`, then the RustpttFloor
/// protobuf bytes (the body of TCP type 103). Handed to Java like a ping reply.
const UDP_TYPE_FLOOR: u8 = 5;
const EVENT_RESYNC: i32 = -1;
const EVENT_SOCKET_ERROR: i32 = -2;
const EVENT_STOPPED: i32 = -3;

struct CryptStateInner {
    init: bool,
    cipher: Option<OcbAes128Cipher>,
    encrypt_iv: [u8; AES_BLOCK_SIZE],
    decrypt_iv: [u8; AES_BLOCK_SIZE],
    decrypt_history: [u8; 256],
    ui_good: u32,
    ui_late: u32,
    ui_lost: u32,
    last_good: Instant,
    last_request: Instant,
}

impl CryptStateInner {
    fn new() -> Self {
        let now = Instant::now();
        Self {
            init: false,
            cipher: None,
            encrypt_iv: [0; AES_BLOCK_SIZE],
            decrypt_iv: [0; AES_BLOCK_SIZE],
            decrypt_history: [0; 256],
            ui_good: 0,
            ui_late: 0,
            ui_lost: 0,
            last_good: now,
            last_request: now,
        }
    }

    fn set_keys(&mut self, key: &[u8; 16], encrypt_iv: &[u8; 16], decrypt_iv: &[u8; 16]) {
        self.cipher = Some(OcbAes128Cipher::new(key));
        self.encrypt_iv.copy_from_slice(encrypt_iv);
        self.decrypt_iv.copy_from_slice(decrypt_iv);
        self.seed_decrypt_history();
        self.init = true;
    }

    /// Mirrors Java `CryptState`: history starts at `decrypt_iv[1] - 1` so the first packet
    /// after a loss is not mistaken for a replay when `decrypt_iv[1] == 0`.
    fn seed_decrypt_history(&mut self) {
        self.decrypt_history
            .fill(self.decrypt_iv[1].wrapping_sub(1));
    }

    /// Replaces only the decrypt IV (server-initiated resync); the encrypt IV, cipher and
    /// counters are left untouched. Returns false without changing anything before keys are set.
    fn set_decrypt_iv(&mut self, decrypt_iv: &[u8; 16]) -> bool {
        if !self.init {
            return false;
        }
        self.decrypt_iv.copy_from_slice(decrypt_iv);
        self.seed_decrypt_history();
        true
    }

    fn current_encrypt_iv(&self) -> Option<[u8; 16]> {
        self.init.then_some(self.encrypt_iv)
    }

    fn encrypt(&mut self, plain: &[u8], out_cipher: &mut [u8]) -> Option<usize> {
        let cipher = self.cipher.as_ref()?;
        if !self.init || out_cipher.len() < plain.len() + 4 {
            return None;
        }
        for b in self.encrypt_iv.iter_mut() {
            *b = b.wrapping_add(1);
            if *b != 0 {
                break;
            }
        }
        let mut tag = [0u8; AES_BLOCK_SIZE];
        cipher
            .encrypt_into(&self.encrypt_iv, plain, &mut out_cipher[4..], &mut tag)
            .ok()?;
        out_cipher[0] = self.encrypt_iv[0];
        out_cipher[1] = tag[0];
        out_cipher[2] = tag[1];
        out_cipher[3] = tag[2];
        Some(plain.len() + 4)
    }

    /// Decrypts `packet` into `out_plain`. Returns `Ok(plain_len)` or `Err(should_resync)`.
    fn decrypt(&mut self, packet: &[u8], out_plain: &mut [u8]) -> Result<usize, bool> {
        let Some(ref cipher) = self.cipher else {
            return Err(false);
        };
        if !self.init || packet.len() < 4 || out_plain.len() < packet.len() - 4 {
            return Err(false);
        }
        let plain_len = packet.len() - 4;
        let save_iv = self.decrypt_iv;
        let iv_byte = packet[0];
        let cur_iv0 = self.decrypt_iv[0];
        let mut restore = false;
        let mut lost: i32 = 0;
        let mut late: i32 = 0;

        if cur_iv0.wrapping_add(1) == iv_byte {
            if iv_byte > cur_iv0 {
                self.decrypt_iv[0] = iv_byte;
            } else if iv_byte < cur_iv0 {
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    *b = b.wrapping_add(1);
                    if *b != 0 {
                        break;
                    }
                }
            } else {
                return Err(self.check_resync());
            }
        } else {
            let mut diff = i32::from(iv_byte) - i32::from(cur_iv0);
            if diff > 128 {
                diff -= 256;
            } else if diff < -128 {
                diff += 256;
            }
            if iv_byte < cur_iv0 && diff > -30 && diff < 0 {
                late = 1;
                lost = -1;
                self.decrypt_iv[0] = iv_byte;
                restore = true;
            } else if iv_byte > cur_iv0 && diff > -30 && diff < 0 {
                late = 1;
                lost = -1;
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    let prev = *b;
                    *b = prev.wrapping_sub(1);
                    if prev != 0 {
                        break;
                    }
                }
                restore = true;
            } else if iv_byte > cur_iv0 && diff > 0 {
                lost = i32::from(iv_byte) - i32::from(cur_iv0) - 1;
                self.decrypt_iv[0] = iv_byte;
            } else if iv_byte < cur_iv0 && diff > 0 {
                lost = 256 - i32::from(cur_iv0) + i32::from(iv_byte) - 1;
                self.decrypt_iv[0] = iv_byte;
                for b in self.decrypt_iv[1..].iter_mut() {
                    *b = b.wrapping_add(1);
                    if *b != 0 {
                        break;
                    }
                }
            } else {
                return Err(self.check_resync());
            }

            if self.decrypt_history[usize::from(self.decrypt_iv[0])] == self.decrypt_iv[1] {
                self.decrypt_iv = save_iv;
                return Err(self.check_resync());
            }
        }

        let mut tag = [0u8; AES_BLOCK_SIZE];
        if cipher
            .decrypt_into(
                &self.decrypt_iv,
                &packet[4..],
                &mut out_plain[..plain_len],
                &mut tag,
            )
            .is_err()
        {
            self.decrypt_iv = save_iv;
            return Err(self.check_resync());
        }
        if tag[0] != packet[1] || tag[1] != packet[2] || tag[2] != packet[3] {
            self.decrypt_iv = save_iv;
            return Err(self.check_resync());
        }
        self.decrypt_history[usize::from(self.decrypt_iv[0])] = self.decrypt_iv[1];
        if restore {
            self.decrypt_iv = save_iv;
        }
        self.ui_good = self.ui_good.wrapping_add(1);
        self.ui_late = self.ui_late.wrapping_add(late as u32);
        self.ui_lost = self.ui_lost.wrapping_add(lost as u32);
        self.last_good = Instant::now();
        Ok(plain_len)
    }

    fn check_resync(&mut self) -> bool {
        let now = Instant::now();
        if now.duration_since(self.last_good) > Duration::from_secs(5)
            && now.duration_since(self.last_request) > Duration::from_secs(5)
        {
            self.last_request = now;
            true
        } else {
            false
        }
    }
}

enum UdpEvent {
    /// A datagram Java handles: a UDP ping reply, or a RustPTT floor message (type 5).
    Datagram(Vec<u8>),
    Resync,
    SocketError,
}

struct UdpEngineShared {
    running: AtomicBool,
    socket: UdpSocket,
    rx_mixer_handle: AtomicI64,
    crypt: Mutex<CryptStateInner>,
    events: Mutex<VecDeque<UdpEvent>>,
    event_cv: Condvar,
    rx_decrypt_errors: AtomicU64,
    ui_good: AtomicU64,
    ui_late: AtomicU64,
    ui_lost: AtomicU64,
    start_instant: Instant,
    last_voice_rx_ms: AtomicU64,
    last_rx: LastRx,
}

/// When the last authenticated datagram (pong or voice) came from the server. The client's TX
/// path rule sends voice over UDP only while this is fresh.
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

impl UdpEngineShared {
    fn push_event(&self, evt: UdpEvent) {
        if let Ok(mut q) = self.events.lock() {
            if q.len() < 32 {
                q.push_back(evt);
            }
            self.event_cv.notify_all();
        }
    }
}

pub struct UdpEngineHandle {
    shared: Arc<UdpEngineShared>,
    rx_thread: Mutex<Option<JoinHandle<()>>>,
}

impl Drop for UdpEngineHandle {
    fn drop(&mut self) {
        self.shared.running.store(false, Ordering::SeqCst);
        self.shared.event_cv.notify_all();
        if let Ok(mut guard) = self.rx_thread.lock()
            && let Some(handle) = guard.take()
        {
            let _ = handle.join();
        }
    }
}

fn run_udp_rx_loop(shared: Arc<UdpEngineShared>) {
    let mut rx_buf = [0u8; UDP_BUFFER_SIZE];
    let mut plain_buf = [0u8; UDP_BUFFER_SIZE];

    while shared.running.load(Ordering::Acquire) {
        match shared.socket.recv(&mut rx_buf) {
            Ok(len) => {
                if len < 5 {
                    shared.rx_decrypt_errors.fetch_add(1, Ordering::Relaxed);
                    continue;
                }
                let dec_res = {
                    let Ok(mut crypt) = shared.crypt.lock() else {
                        continue;
                    };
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

                match dec_res {
                    Ok(plain_len) if plain_len > 0 => {
                        shared.last_rx.mark(shared.start_instant.elapsed());
                        let data_type = (plain_buf[0] >> 5) & 0x7;
                        if data_type == 1 || data_type == UDP_TYPE_FLOOR {
                            // UDPPing, or a floor message (same RustpttFloor bytes as TCP 103):
                            // both go to Java, which owns the ping and floor logic.
                            shared.push_event(UdpEvent::Datagram(plain_buf[..plain_len].to_vec()));
                        } else if data_type == 4 && plain_len >= 3 {
                            // UDPVoiceOpus: route directly into Rust RxMixerEngine
                            let flags = plain_buf[0] & 0x1F;
                            if let Some((session_i64, u1)) =
                                parse_mumble_varint(&plain_buf[1..plain_len])
                                && let Some((seq_i64, u2)) =
                                    parse_mumble_varint(&plain_buf[1 + u1..plain_len])
                            {
                                let session = session_i64 as i32;
                                let payload_start = 1 + u1 + u2;
                                if payload_start < plain_len {
                                    let rx_handle = shared.rx_mixer_handle.load(Ordering::Acquire);
                                    if rx_handle > 0 {
                                        let elapsed_ms =
                                            shared.start_instant.elapsed().as_millis() as u64;
                                        shared
                                            .last_voice_rx_ms
                                            .store(elapsed_ms, Ordering::Relaxed);
                                        push_rx_mixer_packet(
                                            rx_handle,
                                            session,
                                            flags,
                                            seq_i64 as i32,
                                            &plain_buf[payload_start..plain_len],
                                        );
                                    }
                                }
                            }
                        }
                    }
                    Ok(_) => {}
                    Err(should_resync) => {
                        shared.rx_decrypt_errors.fetch_add(1, Ordering::Relaxed);
                        if should_resync {
                            shared.push_event(UdpEvent::Resync);
                        }
                    }
                }
            }
            Err(e) if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut => {
                continue;
            }
            Err(_) => {
                if shared.running.load(Ordering::Acquire) {
                    shared.push_event(UdpEvent::SocketError);
                }
                break;
            }
        }
    }
    shared.running.store(false, Ordering::Release);
    shared.event_cv.notify_all();
}

static UDP_ENGINES: GenTable<Arc<UdpEngineHandle>> = GenTable::new();

fn with_udp_shared<R>(handle: jlong, f: impl FnOnce(&Arc<UdpEngineShared>) -> R) -> Option<R> {
    // Clone only the inner `shared` Arc under the table's read guard. The `UdpEngineHandle` Arc
    // stays owned by the table, so its Drop (which joins the RX thread) runs only on the
    // disconnect caller that `take`s it, never on a real-time caller such as the AAudio callback.
    let shared = UDP_ENGINES.with_ref(handle, |engine| engine.shared.clone())?;
    Some(f(&shared))
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineConnect`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineConnect<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    rx_mixer_handle: jlong,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if host.is_null() || !(1..=65535).contains(&port) {
            return 0;
        }
        let Ok(host_java) = env.get_string(&host) else {
            let _ = env.exception_clear();
            return 0;
        };
        let host_str = host_java.to_string_lossy();
        let Ok(mut addrs) = (host_str.as_ref(), port as u16).to_socket_addrs() else {
            return 0;
        };
        let Some(remote_addr) = addrs.next() else {
            return 0;
        };
        let bind_addr = if remote_addr.is_ipv6() {
            "[::]:0"
        } else {
            "0.0.0.0:0"
        };
        let Ok(socket) = UdpSocket::bind(bind_addr) else {
            return 0;
        };
        if socket.connect(remote_addr).is_err() {
            return 0;
        }
        let _ = socket.set_read_timeout(Some(Duration::from_millis(250)));

        let shared = Arc::new(UdpEngineShared {
            running: AtomicBool::new(true),
            socket,
            rx_mixer_handle: AtomicI64::new(rx_mixer_handle),
            crypt: Mutex::new(CryptStateInner::new()),
            events: Mutex::new(VecDeque::with_capacity(8)),
            event_cv: Condvar::new(),
            rx_decrypt_errors: AtomicU64::new(0),
            ui_good: AtomicU64::new(0),
            ui_late: AtomicU64::new(0),
            ui_lost: AtomicU64::new(0),
            start_instant: Instant::now(),
            last_voice_rx_ms: AtomicU64::new(0),
            last_rx: LastRx::new(),
        });

        let thread_shared = shared.clone();
        let Ok(rx_thread) = thread::Builder::new()
            .name("MumlaRustUdpRx".to_string())
            .spawn(move || run_udp_rx_loop(thread_shared))
        else {
            return 0;
        };

        let engine = Arc::new(UdpEngineHandle {
            shared,
            rx_thread: Mutex::new(Some(rx_thread)),
        });

        UDP_ENGINES.insert(engine)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineSetCryptKeys`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineSetCryptKeys<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    key: JByteArray<'local>,
    enc_iv: JByteArray<'local>,
    dec_iv: JByteArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut k = [0i8; 16];
        let mut e = [0i8; 16];
        let mut d = [0i8; 16];
        if key.is_null()
            || enc_iv.is_null()
            || dec_iv.is_null()
            || env.get_byte_array_region(&key, 0, &mut k).is_err()
            || env.get_byte_array_region(&enc_iv, 0, &mut e).is_err()
            || env.get_byte_array_region(&dec_iv, 0, &mut d).is_err()
        {
            let _ = env.exception_clear();
            return JNI_FALSE;
        }
        let k_u8: [u8; 16] = k.map(|v| v as u8);
        let e_u8: [u8; 16] = e.map(|v| v as u8);
        let d_u8: [u8; 16] = d.map(|v| v as u8);
        let ok = with_udp_shared(handle, |shared| {
            if let Ok(mut crypt) = shared.crypt.lock() {
                crypt.set_keys(&k_u8, &e_u8, &d_u8);
                true
            } else {
                false
            }
        })
        .unwrap_or(false);
        if ok { JNI_TRUE } else { JNI_FALSE }
    }))
    .unwrap_or(JNI_FALSE)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineSetDecryptIv`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineSetDecryptIv<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    dec_iv: JByteArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut d = [0i8; 16];
        if dec_iv.is_null() || env.get_byte_array_region(&dec_iv, 0, &mut d).is_err() {
            let _ = env.exception_clear();
            return JNI_FALSE;
        }
        let d_u8: [u8; 16] = d.map(|v| v as u8);
        let ok = with_udp_shared(handle, |shared| {
            shared
                .crypt
                .lock()
                .map(|mut crypt| crypt.set_decrypt_iv(&d_u8))
                .unwrap_or(false)
        })
        .unwrap_or(false);
        if ok { JNI_TRUE } else { JNI_FALSE }
    }))
    .unwrap_or(JNI_FALSE)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineGetEncryptIv`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineGetEncryptIv<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_enc_iv: JByteArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if out_enc_iv.is_null() {
            return JNI_FALSE;
        }
        let Ok(len) = env.get_array_length(&out_enc_iv) else {
            let _ = env.exception_clear();
            return JNI_FALSE;
        };
        if len < 16 {
            return JNI_FALSE;
        }
        let Some(enc) = with_udp_shared(handle, |shared| {
            shared
                .crypt
                .lock()
                .ok()
                .and_then(|crypt| crypt.current_encrypt_iv())
        })
        .flatten() else {
            return JNI_FALSE;
        };
        let e_i8: [i8; 16] = enc.map(|v| v as i8);
        if env.set_byte_array_region(&out_enc_iv, 0, &e_i8).is_err() {
            let _ = env.exception_clear();
            return JNI_FALSE;
        }
        JNI_TRUE
    }))
    .unwrap_or(JNI_FALSE)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineSetRxMixer`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineSetRxMixer<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    rx_mixer_handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        with_udp_shared(handle, |shared| {
            shared
                .rx_mixer_handle
                .store(rx_mixer_handle, Ordering::Release);
        });
    }));
}

/// Encrypts and sends a plaintext Mumble UDP packet directly from Rust (zero JNI).
pub(crate) fn send_voice_packet(handle: jlong, plain_data: &[u8]) -> bool {
    if handle <= 0 || plain_data.is_empty() || plain_data.len() + 4 > UDP_BUFFER_SIZE {
        return false;
    }
    with_udp_shared(handle, |shared| {
        let mut cipher_buf = [0u8; UDP_BUFFER_SIZE];
        let enc_len = {
            let Ok(mut crypt) = shared.crypt.lock() else {
                return false;
            };
            let Some(n) = crypt.encrypt(plain_data, &mut cipher_buf) else {
                return false;
            };
            n
        };
        shared.socket.send(&cipher_buf[..enc_len]).is_ok()
    })
    .unwrap_or(false)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineSend`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineSend<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    plain_data: JByteArray<'local>,
    len: jint,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(plain_len) = usize::try_from(len) else {
            return JNI_FALSE;
        };
        if plain_data.is_null() || plain_len == 0 || plain_len + 4 > UDP_BUFFER_SIZE {
            return JNI_FALSE;
        }
        let mut plain_buf = [0i8; UDP_BUFFER_SIZE];
        if env
            .get_byte_array_region(&plain_data, 0, &mut plain_buf[..plain_len])
            .is_err()
        {
            let _ = env.exception_clear();
            return JNI_FALSE;
        }
        let mut plain_u8 = [0u8; UDP_BUFFER_SIZE];
        for (dst, &src) in plain_u8[..plain_len]
            .iter_mut()
            .zip(plain_buf[..plain_len].iter())
        {
            *dst = src as u8;
        }
        if send_voice_packet(handle, &plain_u8[..plain_len]) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEnginePollEvent`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEnginePollEvent<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_ping_bytes: JByteArray<'local>,
    timeout_ms: jlong,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        with_udp_shared(handle, |shared| {
            let Ok(mut q) = shared.events.lock() else {
                return EVENT_STOPPED;
            };
            if q.is_empty() && shared.running.load(Ordering::Acquire) && timeout_ms > 0 {
                let ms = u64::try_from(timeout_ms).unwrap_or(200);
                let (guard, _) = match shared.event_cv.wait_timeout(q, Duration::from_millis(ms)) {
                    Ok(res) => res,
                    Err(p) => p.into_inner(),
                };
                q = guard;
            }
            match q.pop_front() {
                Some(UdpEvent::Datagram(bytes)) => {
                    if !out_ping_bytes.is_null() {
                        let i8_slice: Vec<i8> = bytes.iter().map(|&b| b as i8).collect();
                        let max_len = env
                            .get_array_length(&out_ping_bytes)
                            .ok()
                            .and_then(|n| usize::try_from(n).ok())
                            .unwrap_or(0);
                        let copy_len = i8_slice.len().min(max_len);
                        if copy_len > 0
                            && env
                                .set_byte_array_region(&out_ping_bytes, 0, &i8_slice[..copy_len])
                                .is_err()
                        {
                            let _ = env.exception_clear();
                            return 0;
                        }
                        jint::try_from(copy_len).unwrap_or(EVENT_PING)
                    } else {
                        0
                    }
                }
                Some(UdpEvent::Resync) => EVENT_RESYNC,
                Some(UdpEvent::SocketError) => EVENT_SOCKET_ERROR,
                None => {
                    if shared.running.load(Ordering::Acquire) {
                        0
                    } else {
                        EVENT_STOPPED
                    }
                }
            }
        })
        .unwrap_or(EVENT_STOPPED)
    }))
    .unwrap_or(EVENT_STOPPED)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineGetStats`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineGetStats<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_stats: JLongArray<'local>,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if out_stats.is_null() {
            return;
        }
        with_udp_shared(handle, |shared| {
            let stats = [
                shared.ui_good.load(Ordering::Relaxed) as i64,
                shared.ui_late.load(Ordering::Relaxed) as i64,
                shared.ui_lost.load(Ordering::Relaxed) as i64,
                shared.rx_decrypt_errors.load(Ordering::Relaxed) as i64,
                shared.last_voice_rx_ms.load(Ordering::Relaxed) as i64,
            ];
            if env.set_long_array_region(&out_stats, 0, &stats).is_err() {
                let _ = env.exception_clear();
            }
        });
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineLastRxAgeMs`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineLastRxAgeMs<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        with_udp_shared(handle, |shared| {
            shared.last_rx.age_ms(shared.start_instant.elapsed())
        })
        .unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeUdpEngineDisconnect`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeUdpEngineDisconnect<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let removed = UDP_ENGINES.take(handle);
        drop(removed); // Triggers Drop -> stops running flag, wakes cv, joins RX thread
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn keyed(eiv: [u8; 16], div: [u8; 16]) -> CryptStateInner {
        let mut st = CryptStateInner::new();
        st.set_keys(&[7u8; 16], &eiv, &div);
        st
    }

    fn seal(sender: &mut CryptStateInner, n: usize) -> Vec<Vec<u8>> {
        (0..n)
            .map(|i| {
                let plain = [i as u8, 1, 2, 3];
                let mut out = vec![0u8; plain.len() + 4];
                let len = sender.encrypt(&plain, &mut out).expect("encrypt");
                out.truncate(len);
                out
            })
            .collect()
    }

    fn pair() -> (CryptStateInner, CryptStateInner) {
        let mut iv = [0u8; 16];
        iv[0] = 0x10;
        let mut other = [0u8; 16];
        other[0] = 0x55;
        (keyed(iv, iv), keyed(other, iv))
    }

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

    #[test]
    fn first_packet_after_loss_accepted_when_div1_is_zero() {
        let (mut sender, mut rx) = pair();
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        // pkts[1] lost
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
    }

    #[test]
    fn replay_still_rejected_after_seeding() {
        let (mut sender, mut rx) = pair();
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
        assert!(rx.decrypt(&pkts[2], &mut out).is_err());
    }

    fn iv(b0: u8, b1: u8) -> [u8; 16] {
        let mut v = [0u8; 16];
        v[0] = b0;
        v[1] = b1;
        v
    }

    #[test]
    fn set_decrypt_iv_keeps_encrypt_iv() {
        let mut s = keyed(iv(0x10, 0), iv(0x20, 0));
        seal(&mut s, 5);
        assert!(s.set_decrypt_iv(&iv(0x80, 0x05)));
        assert_eq!(s.current_encrypt_iv().unwrap()[0], 0x15);
        assert_eq!(s.decrypt_iv, iv(0x80, 0x05));
    }

    #[test]
    fn current_encrypt_iv_reports_advanced_iv() {
        let mut s = keyed(iv(0x10, 0), [0; 16]);
        seal(&mut s, 300);
        let enc = s.current_encrypt_iv().unwrap();
        assert_eq!((enc[0], enc[1]), (0x3c, 0x01)); // 0x10 + 300 = 0x13c
    }

    #[test]
    fn set_decrypt_iv_rejected_before_keys() {
        let mut s = CryptStateInner::new();
        assert!(!s.set_decrypt_iv(&[1; 16]));
        assert!(s.current_encrypt_iv().is_none());
        assert_eq!(s.decrypt_iv, [0; 16]);
    }

    #[test]
    fn first_packet_after_loss_accepted_after_decrypt_iv_resync() {
        let mut sender = keyed(iv(0x10, 0), iv(0x10, 0));
        // Receiver starts on a different decrypt IV whose seeded history (0x00) would
        // reject pkts[2] as a replay unless set_decrypt_iv reseeds it.
        let mut rx = keyed(iv(0x55, 0), iv(0x20, 0x01));
        assert!(rx.set_decrypt_iv(&iv(0x10, 0)));
        let pkts = seal(&mut sender, 3);
        let mut out = [0u8; 16];
        assert!(rx.decrypt(&pkts[0], &mut out).is_ok());
        // pkts[1] lost
        assert!(rx.decrypt(&pkts[2], &mut out).is_ok());
    }
}
