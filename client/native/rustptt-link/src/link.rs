//! One connection to the server, ported from the Java `HumlaConnection` / `HumlaTCP` /
//! `HumlaUDP` / `LivenessProber`: connect, route messages, keep it alive, pick the voice path,
//! and end it exactly once.
//!
//! Threads per link: the link thread (connect, then read frames), a writer for control
//! messages, a timer for every deadline (keepalive tick, network probe, voice-UDP idle return,
//! RX ping), and the UDP RX thread. Tunnelled TX voice is written by the caller, like the old
//! `sendTunnelDirect`, without allocation.

use std::cell::RefCell;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, SyncSender, TrySendError, sync_channel};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError, Weak};
use std::thread;
use std::time::{Duration, Instant};

use prost::Message as _;
use rustptt_wire::{tcp, udp as wire_udp};

use crate::crypt_setup::{CryptEngine, CryptSetupResult, CryptSetupState};
use crate::keepalive::{
    LOGIN_TIMEOUT_MS, MAX_MISSED_TCP_PINGS, NETWORK_PROBE_TIMEOUT_MS, PONG_RETRIES,
    PONG_RETRY_TIMEOUT_MS, PONG_TIMEOUT_MS, PingStats, VOICE_UDP_IDLE_TIMEOUT_S,
    clamp_ping_interval_s, decode_udp_ping, encode_udp_ping, tcp_read_timeout_ms,
};
use crate::proto;
use crate::tls::{self, ReadError, TlsChannel};
use crate::transport::{
    IdleTimeoutAction, RX_PING_INTERVAL_MS, RxUdpPing, StandbyTransition, Switch,
    TransportController, UdpRefusal, UdpTxPath,
};
use crate::udp::{UdpEngine, UdpEvents};
use crate::{DisconnectReason, Event, Host, VoiceSink, msg};

/// Control frames that may wait for the writer before the link gives up on the socket.
const CONTROL_QUEUE: usize = 1024;

/// TX voice packets that may wait for the TCP tunnel (20 ms each: about 1.3 s). More are
/// dropped: the audio thread never waits for the socket, and older voice is useless anyway.
const VOICE_QUEUE: usize = 64;

/// Work for the writer thread.
enum Frame {
    /// A control message: its type and protobuf body.
    Control(u16, Vec<u8>),
    /// Tunnel voice is waiting in [`VoiceQueue`].
    Voice,
}

/// Tunnel voice for the writer: a bounded FIFO whose buffers are reused, so queueing a
/// packet allocates nothing once the pool is warm.
#[derive(Default)]
struct VoiceQueue {
    q: Mutex<std::collections::VecDeque<Vec<u8>>>,
    pool: Mutex<Vec<Vec<u8>>>,
    /// A [`Frame::Voice`] wake-up is queued or the writer is about to drain.
    pending: AtomicBool,
    dropped: std::sync::atomic::AtomicU64,
}

impl VoiceQueue {
    /// Queues a copy of `packet`; false when the queue is full (the packet is dropped).
    fn push(&self, packet: &[u8]) -> bool {
        let mut buf = lock(&self.pool).pop().unwrap_or_default();
        buf.clear();
        buf.extend_from_slice(packet);
        let mut q = lock(&self.q);
        if q.len() >= VOICE_QUEUE {
            drop(q);
            lock(&self.pool).push(buf);
            self.dropped.fetch_add(1, Ordering::Relaxed);
            return false;
        }
        q.push_back(buf);
        true
    }

    fn pop(&self) -> Option<Vec<u8>> {
        lock(&self.q).pop_front()
    }

    fn recycle(&self, buf: Vec<u8>) {
        let mut pool = lock(&self.pool);
        if pool.len() < VOICE_QUEUE {
            pool.push(buf);
        }
    }

    fn clear(&self) {
        let mut q = lock(&self.q);
        while let Some(b) = q.pop_front() {
            drop(q);
            self.recycle(b);
            q = lock(&self.q);
        }
    }
}

#[derive(Debug, Clone)]
pub struct LinkConfig {
    pub host: String,
    pub port: u16,
    /// The user setting "TCP only": never open UDP.
    pub force_tcp: bool,
    /// Initial keepalive interval; later [`Link::set_ping_interval`].
    pub ping_interval_s: u32,
    /// Initial cellular TCP standby.
    pub tcp_standby: bool,
}

/// A snapshot of the link's counters (the Java `HumlaCoreMetrics` network part).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct Metrics {
    pub tcp_rtt_us: u64,
    pub tcp_rtt_avg_us: u64,
    pub udp_rtt_us: u64,
    pub udp_rtt_avg_us: u64,
    pub using_udp: bool,
    pub udp_fallbacks: u64,
    pub ping_timeouts: u64,
    pub good: u64,
    pub late: u64,
    pub lost: u64,
    pub resync: u64,
    pub rx_decrypt_errors: u64,
    pub remote_good: u64,
    pub remote_late: u64,
    pub remote_lost: u64,
}

// ---------------------------------------------------------------------------------------------
// Callback gate: no callback runs after disconnect() returns
// ---------------------------------------------------------------------------------------------

thread_local! {
    /// Gates whose callback this thread is inside (a callback may call disconnect()).
    static ENTERED: RefCell<Vec<usize>> = const { RefCell::new(Vec::new()) };
}

struct Gate {
    state: Mutex<(bool, usize)>,
    cv: Condvar,
}

struct GateGuard<'a>(&'a Gate);

impl Drop for GateGuard<'_> {
    fn drop(&mut self) {
        let id = std::ptr::from_ref(self.0) as usize;
        ENTERED.with(|e| {
            let mut e = e.borrow_mut();
            if let Some(i) = e.iter().rposition(|x| *x == id) {
                e.remove(i);
            }
        });
        let mut s = lock(&self.0.state);
        s.1 -= 1;
        self.0.cv.notify_all();
    }
}

impl Gate {
    fn new() -> Self {
        Self {
            state: Mutex::new((true, 0)),
            cv: Condvar::new(),
        }
    }

    fn enter(&self) -> Option<GateGuard<'_>> {
        let mut s = lock(&self.state);
        if !s.0 {
            return None;
        }
        s.1 += 1;
        drop(s);
        let id = std::ptr::from_ref(self) as usize;
        ENTERED.with(|e| e.borrow_mut().push(id));
        Some(GateGuard(self))
    }

    /// Closes the gate and waits for callbacks in flight on other threads. Called from inside a
    /// callback it only closes: two callback threads waiting for each other would never return.
    fn close(&self) {
        let id = std::ptr::from_ref(self) as usize;
        let own = ENTERED.with(|e| e.borrow().iter().filter(|x| **x == id).count());
        let mut s = lock(&self.state);
        s.0 = false;
        if own > 0 {
            return;
        }
        while s.1 > 0 {
            s = self.cv.wait(s).unwrap_or_else(PoisonError::into_inner);
        }
    }
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

// ---------------------------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------------------------

/// A keepalive ping that waits for its pong.
#[derive(Clone, Copy)]
struct PongCheck {
    /// When to repeat the ping, or give up.
    at: Instant,
    retries: u32,
    /// [`Inner::rx_frames`] when the wait (re)started.
    rx_frames: u64,
}

struct St {
    connected: bool,
    synced: bool,
    session: u32,
    transport: TransportController,
    tx_path: UdpTxPath,
    rx_ping: RxUdpPing,
    udp_refusal: UdpRefusal,
    ping_stats: PingStats,
    ping_interval_s: u32,
    awaiting_tcp_pong: bool,
    missed_tcp_pings: u32,
    ping_timeouts: u64,
    pong_token: u64,
    remote: [u32; 4],
    crypt: CryptSetupState,
    /// The UDP engine was started on this TCP connection (never twice; see `crypt_setup`).
    udp_started: bool,
    // Deadlines run by the timer thread.
    /// ServerSync must arrive by then; cleared when it does.
    login: Option<Instant>,
    next_ping: Option<Instant>,
    /// Set by a keepalive ping, cleared by any pong.
    pong_check: Option<PongCheck>,
    last_ping_tick: Option<Instant>,
    probe: Option<(Instant, u64)>,
    voice_idle: Option<Instant>,
    next_rx_ping: Option<Instant>,
    timer_exit: bool,
}

struct Inner {
    host: String,
    port: u16,
    app: Arc<dyn Host>,
    gate: Gate,
    start: Instant,
    closed: AtomicBool,
    fatal_once: AtomicBool,
    chan: Mutex<Option<Arc<TlsChannel>>>,
    udp: Mutex<Option<Arc<UdpEngine>>>,
    sink: Mutex<Option<Arc<dyn VoiceSink>>>,
    control: Mutex<Option<SyncSender<Frame>>>,
    voice: VoiceQueue,
    /// TCP frames received; any of them proves the connection alive.
    rx_frames: AtomicU64,
    st: Mutex<St>,
    /// Wakes the timer thread (deadline changed or exit) and pong waiters.
    cv: Condvar,
}

/// A connection to RustPTT-Server. Dropping it without [`Link::disconnect`] leaves it running.
pub struct Link {
    inner: Arc<Inner>,
}

impl std::fmt::Debug for Link {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Link")
            .field("host", &self.inner.host)
            .field("port", &self.inner.port)
            .finish_non_exhaustive()
    }
}

impl Link {
    /// Starts connecting on a new thread and returns at once; events report progress.
    pub fn connect(cfg: LinkConfig, app: Arc<dyn Host>, sink: Option<Arc<dyn VoiceSink>>) -> Link {
        let mut transport = TransportController::new();
        transport.set_force_tcp(cfg.force_tcp);
        transport.set_tcp_standby(cfg.tcp_standby, false, false);
        transport.reset_for_new_connection();
        let start = Instant::now();
        let inner = Arc::new(Inner {
            host: cfg.host,
            port: cfg.port,
            app,
            gate: Gate::new(),
            start,
            closed: AtomicBool::new(false),
            fatal_once: AtomicBool::new(false),
            chan: Mutex::new(None),
            udp: Mutex::new(None),
            sink: Mutex::new(sink),
            control: Mutex::new(None),
            voice: VoiceQueue::default(),
            rx_frames: AtomicU64::new(0),
            st: Mutex::new(St {
                connected: false,
                synced: false,
                session: 0,
                transport,
                tx_path: UdpTxPath::new(),
                rx_ping: RxUdpPing::default(),
                udp_refusal: UdpRefusal::default(),
                ping_stats: PingStats::default(),
                ping_interval_s: clamp_ping_interval_s(cfg.ping_interval_s),
                awaiting_tcp_pong: false,
                missed_tcp_pings: 0,
                ping_timeouts: 0,
                pong_token: 0,
                remote: [0; 4],
                crypt: CryptSetupState::default(),
                udp_started: false,
                login: Some(start + Duration::from_millis(LOGIN_TIMEOUT_MS)),
                next_ping: None,
                pong_check: None,
                last_ping_tick: None,
                probe: None,
                voice_idle: None,
                next_rx_ping: None,
                timer_exit: false,
            }),
            cv: Condvar::new(),
        });
        let run = inner.clone();
        let spawned = thread::Builder::new()
            .name("RustpttLink".into())
            .spawn(move || run.run());
        if spawned.is_err() {
            inner.fatal(
                DisconnectReason::OtherError,
                "Could not start the connection thread",
            );
        }
        Link { inner }
    }

    /// Any control message (protobuf body).
    pub fn send(&self, msg_type: u16, body: &[u8]) {
        self.inner.send_tcp(msg_type, body.to_vec());
    }

    /// One plaintext TX voice packet: over UDP when the transport and [`UdpTxPath`] allow,
    /// else through the TCP tunnel.
    pub fn send_voice(&self, packet: &[u8]) {
        self.inner.send_voice(packet);
    }

    /// Sends a floor message once over UDP (type 5). False without UDP or keys.
    pub fn send_floor_datagram(&self, body: &[u8]) -> bool {
        self.inner.send_floor_datagram(body)
    }

    /// The UDP engine TX voice should use right now, or None for the tunnel. Also sends the
    /// spurt's 1 s ping (see [`UdpTxPath`]).
    pub fn active_udp(&self) -> Option<Arc<UdpEngine>> {
        self.inner.active_udp()
    }

    pub fn set_voice_sink(&self, sink: Option<Arc<dyn VoiceSink>>) {
        *lock(&self.inner.sink) = sink.clone();
        if let Some(u) = self.inner.udp() {
            u.set_sink(sink);
        }
    }

    pub fn set_ping_interval(&self, seconds: u32) {
        self.inner.set_ping_interval(seconds);
    }

    pub fn set_tcp_standby(&self, on: bool) {
        self.inner.set_tcp_standby(on);
    }

    pub fn on_voice_activity(&self, local_tx: bool) {
        self.inner.on_voice_activity(local_tx);
    }

    pub fn on_tx_press(&self) {
        self.inner.on_tx_press();
    }

    pub fn on_tx_talk(&self, talking: bool) {
        self.inner.on_tx_talk(talking);
    }

    pub fn on_remote_floor_taken(&self) {
        self.inner.on_remote_floor_taken();
    }

    pub fn on_remote_talk_state(&self, session: u32, talking: bool) {
        self.inner.on_remote_talk_state(session, talking);
    }

    /// A TCP ping right now (e.g. a location fix is queued for the heartbeat).
    pub fn ping_now(&self) {
        let i = &self.inner;
        if i.connected_and_synced() {
            i.send_tcp_ping(i.elapsed_us());
        }
    }

    /// After a network switch: if no TCP pong arrives within 3 s, the link ends with
    /// NETWORK_LOST so the app reconnects instead of stalling on a half-open socket.
    pub fn probe_network(&self) {
        self.inner.probe_network(true);
    }

    /// The same probe for a PTT press that got no answer. One still waiting for its pong goes on
    /// unchanged: repeated presses neither send more pings nor put off its deadline.
    pub fn check_link(&self) {
        self.inner.probe_network(false);
    }

    /// Sends an extra TCP ping and waits for the next pong (the keepalive learner's control
    /// sample). Blocking. None when not synced or no pong within `timeout`.
    pub fn ping_and_await_pong(&self, timeout: Duration) -> Option<Duration> {
        self.inner.ping_and_await_pong(timeout)
    }

    pub fn is_connected(&self) -> bool {
        lock(&self.inner.st).connected
    }

    pub fn is_synchronized(&self) -> bool {
        lock(&self.inner.st).synced
    }

    pub fn is_using_udp(&self) -> bool {
        let st = lock(&self.inner.st);
        st.transport.is_using_udp() && !st.transport.should_force_tcp()
    }

    pub fn is_tcp_standby(&self) -> bool {
        lock(&self.inner.st).transport.is_tcp_standby()
    }

    pub fn ping_interval_s(&self) -> u32 {
        lock(&self.inner.st).ping_interval_s
    }

    /// The TCP socket's read timeout (2 × ping interval + 10 s), once the socket exists.
    pub fn tcp_read_timeout(&self) -> Option<Duration> {
        lock(&self.inner.chan)
            .as_ref()
            .and_then(|c| c.read_timeout())
    }

    pub fn metrics(&self) -> Metrics {
        self.inner.metrics()
    }

    /// Stops everything. No event is delivered after this returns (unless called from inside an
    /// event, where it returns at once).
    pub fn disconnect(&self) {
        let i = &self.inner;
        i.closed.store(true, Ordering::SeqCst);
        i.gate.close();
        i.teardown();
    }
}

// ---------------------------------------------------------------------------------------------
// Link internals
// ---------------------------------------------------------------------------------------------

impl Inner {
    fn st(&self) -> MutexGuard<'_, St> {
        lock(&self.st)
    }

    fn udp(&self) -> Option<Arc<UdpEngine>> {
        lock(&self.udp).clone()
    }

    fn udp_running(&self) -> Option<Arc<UdpEngine>> {
        self.udp().filter(|u| u.is_running())
    }

    fn elapsed_us(&self) -> u64 {
        u64::try_from(self.start.elapsed().as_micros()).unwrap_or(u64::MAX)
    }

    fn now_ms(&self) -> i64 {
        i64::try_from(self.start.elapsed().as_millis()).unwrap_or(i64::MAX)
    }

    fn connected_and_synced(&self) -> bool {
        let st = self.st();
        st.connected && st.synced
    }

    // --- events ---------------------------------------------------------------------------

    fn emit(&self, ev: Event<'_>) {
        if self.closed.load(Ordering::SeqCst) {
            return;
        }
        if let Some(_g) = self.gate.enter() {
            self.app.on_event(ev);
        }
    }

    fn log(&self, line: &str) {
        self.emit(Event::Log {
            keepalive: false,
            line,
        });
    }

    fn klog(&self, line: &str) {
        self.emit(Event::Log {
            keepalive: true,
            line,
        });
    }

    fn warning(&self, text: &str) {
        self.emit(Event::Warning(text));
    }

    fn notify_next_heartbeat(&self, delay_ms: u64, interval_s: u32) {
        self.emit(Event::NextHeartbeat {
            delay_ms,
            interval_s,
        });
    }

    fn ping_extras(&self) -> Vec<u8> {
        if self.closed.load(Ordering::SeqCst) {
            return Vec::new();
        }
        match self.gate.enter() {
            Some(_g) => self.app.ping_extras(),
            None => Vec::new(),
        }
    }

    fn host_voice_active(&self) -> bool {
        if self.closed.load(Ordering::SeqCst) {
            return false;
        }
        match self.gate.enter() {
            Some(_g) => self.app.voice_active(),
            None => false,
        }
    }

    // --- lifecycle --------------------------------------------------------------------------

    /// Ends the link once with `reason` (the old `handleFatalException`).
    fn fatal(&self, reason: DisconnectReason, message: &str) {
        if self.fatal_once.swap(true, Ordering::SeqCst) || self.closed.load(Ordering::SeqCst) {
            return;
        }
        self.log(&format!(
            "W Fatal connection exception ({}): {message}",
            reason.as_str()
        ));
        self.klog(&format!("FATAL {}: {message}", reason.as_str()));
        // Closed before the teardown, so a connect still in progress on the link thread sees it
        // and drops its socket, and no Message or Warning from another thread follows
        // Disconnected.
        self.closed.store(true, Ordering::SeqCst);
        self.teardown();
        // Delivered even though the link is closed (the gate, not `closed`, guards it).
        if let Some(_g) = self.gate.enter() {
            self.app.on_event(Event::Disconnected { reason, message });
        }
    }

    /// Stops every thread and socket (the old `disconnect()`).
    fn teardown(&self) {
        {
            let mut st = self.st();
            st.connected = false;
            st.synced = false;
            st.login = None;
            st.next_ping = None;
            st.pong_check = None;
            st.probe = None;
            st.voice_idle = None;
            st.next_rx_ping = None;
            st.rx_ping.reset();
            st.udp_refusal.clear();
            st.transport.reset_for_disconnect();
            st.tx_path.reset();
            st.timer_exit = true;
        }
        self.cv.notify_all();
        lock(&self.control).take();
        self.voice.clear();
        if let Some(c) = lock(&self.chan).take() {
            c.shutdown();
        }
        if let Some(u) = lock(&self.udp).take() {
            u.stop();
        }
    }

    fn run(self: Arc<Self>) {
        // First: it also enforces the login deadline, over every blocking step below.
        self.spawn_timer();
        let interval = self.st().ping_interval_s;
        let timeout = Duration::from_millis(tcp_read_timeout_ms(interval));
        self.log(&format!("I Connecting to {}:{}", self.host, self.port));
        let deadline = self.start + Duration::from_millis(LOGIN_TIMEOUT_MS);
        let chan = match tls::connect(&self.host, self.port, deadline, timeout) {
            Ok(c) => Arc::new(c),
            Err(e) => {
                self.fatal(e.reason, &e.message);
                return;
            }
        };
        if self.closed.load(Ordering::SeqCst) {
            chan.shutdown();
            return;
        }
        let mut reader = match chan.reader() {
            Ok(r) => r,
            Err(e) => {
                self.fatal(
                    DisconnectReason::SocketIoError,
                    &format!("Socket error while communicating with host: {e}"),
                );
                return;
            }
        };
        *lock(&self.chan) = Some(chan.clone());
        // set_ping_interval() during the handshake could not reach the socket yet: apply the
        // interval as it is now (later changes find the channel).
        chan.set_read_timeout(Duration::from_millis(tcp_read_timeout_ms(
            self.st().ping_interval_s,
        )));
        let (tx, rx) = sync_channel::<Frame>(CONTROL_QUEUE);
        *lock(&self.control) = Some(tx);
        self.spawn_writer(chan.clone(), rx);
        let hard_tcp_only = {
            let mut st = self.st();
            st.connected = true;
            st.transport.is_hard_tcp_only()
        };
        // Start UDP unless TCP is forced by the user. In cellular TCP standby the idle socket
        // costs nothing and lets voice promote to UDP at once. Never twice per TCP connection.
        let start_udp = !hard_tcp_only && !std::mem::replace(&mut self.st().udp_started, true);
        let mut udp_failed = false;
        if start_udp {
            let events: Weak<dyn UdpEvents> = Arc::downgrade(&(self.clone() as Arc<dyn UdpEvents>));
            let sink = lock(&self.sink).clone();
            match UdpEngine::connect(chan.peer(), sink, events) {
                Ok(u) => *lock(&self.udp) = Some(u),
                Err(e) => {
                    // The old HumlaUDP reported this as a UDP error: TCP tunnel from now on.
                    self.log(&format!("W UDP socket failed: {e}"));
                    self.st().transport.on_udp_connection_error();
                    udp_failed = true;
                }
            }
        }
        if self.closed.load(Ordering::SeqCst) {
            self.teardown();
            return;
        }
        self.emit(Event::Connected);
        if udp_failed {
            // As the old onUDPConnectionError: tell the server to tunnel, and the user.
            self.warning("UDP connection thread failed. Falling back to TCP.");
            self.enable_force_tcp();
        }

        loop {
            let frame = reader.next_frame();
            if self.closed.load(Ordering::SeqCst) {
                return;
            }
            match frame {
                Ok((ty, body)) => self.on_frame(ty, body),
                Err(ReadError::Eof) => {
                    self.fatal(
                        DisconnectReason::SocketEof,
                        "Connection closed by remote host",
                    );
                    return;
                }
                Err(ReadError::Timeout) => {
                    self.fatal(DisconnectReason::PingTimeout, "TCP read timed out");
                    return;
                }
                Err(ReadError::BadFrame(m)) => {
                    self.fatal(
                        DisconnectReason::SocketIoError,
                        &format!("An error occurred when communicating with the host: {m}"),
                    );
                    return;
                }
                Err(ReadError::Io(e)) => {
                    self.fatal(
                        DisconnectReason::SocketIoError,
                        &format!("Socket error while communicating with host: {e}"),
                    );
                    return;
                }
            }
        }
    }

    fn spawn_writer(self: &Arc<Self>, chan: Arc<TlsChannel>, rx: Receiver<Frame>) {
        let me = Arc::downgrade(self);
        let spawned = thread::Builder::new()
            .name("RustpttLinkTx".into())
            .spawn(move || {
                let fail = |what: &str, e: std::io::Error| {
                    if let Some(me) = me.upgrade() {
                        me.fatal(
                            DisconnectReason::SocketIoError,
                            &format!("Failed to write {what}: {e}"),
                        );
                    }
                };
                while let Ok(frame) = rx.recv() {
                    match frame {
                        Frame::Control(ty, body) => {
                            if let Err(e) = chan.write_frame(ty, &body) {
                                fail("TCP message", e);
                                return;
                            }
                        }
                        Frame::Voice => {
                            let Some(me) = me.upgrade() else { return };
                            // Cleared before draining: a packet queued after the last pop
                            // queues a new wake-up.
                            me.voice.pending.store(false, Ordering::SeqCst);
                            while let Some(buf) = me.voice.pop() {
                                let r = chan.write_frame(msg::UDP_TUNNEL, &buf);
                                me.voice.recycle(buf);
                                if let Err(e) = r {
                                    drop(me);
                                    fail("TCP tunnel voice packet", e);
                                    return;
                                }
                            }
                        }
                    }
                }
            });
        if spawned.is_err() {
            self.fatal(
                DisconnectReason::OtherError,
                "Could not start the writer thread",
            );
        }
    }

    fn spawn_timer(self: &Arc<Self>) {
        let me = self.clone();
        let spawned = thread::Builder::new()
            .name("RustpttLinkTimer".into())
            .spawn(move || me.run_timer());
        if spawned.is_err() {
            self.fatal(
                DisconnectReason::OtherError,
                "Could not start the timer thread",
            );
        }
    }

    // --- sending ----------------------------------------------------------------------------

    fn send_tcp(&self, msg_type: u16, body: Vec<u8>) {
        if !self.st().connected {
            return;
        }
        let Some(tx) = lock(&self.control).clone() else {
            return;
        };
        match tx.try_send(Frame::Control(msg_type, body)) {
            Ok(()) => {}
            Err(TrySendError::Full(_)) => self.fatal(
                DisconnectReason::SocketIoError,
                "Failed to write TCP message: send queue full",
            ),
            Err(TrySendError::Disconnected(_)) => {}
        }
    }

    fn send_msg<M: prost::Message>(&self, msg_type: u16, m: &M) {
        self.send_tcp(msg_type, m.encode_to_vec());
    }

    /// Asks the server to tunnel voice over TCP (a dummy UDPTunnel of 3 zero bytes).
    fn enable_force_tcp(&self) {
        self.send_msg(msg::UDP_TUNNEL, &proto::UdpTunnel { packet: vec![0; 3] });
    }

    /// The pings around voice; skipped while a refused UDP port is left alone.
    fn send_udp_ping(&self, timestamp_us: u64) {
        if self.st().udp_refusal.may_try(self.now_ms()) {
            self.send_udp_ping_now(timestamp_us);
        }
    }

    fn send_udp_ping_now(&self, timestamp_us: u64) {
        let (buf, len) = encode_udp_ping(timestamp_us);
        self.send_udp_forced(&buf[..len]);
    }

    /// A datagram that only ever goes over UDP (pings): dropped while voice is forced onto TCP.
    fn send_udp_forced(&self, packet: &[u8]) {
        {
            let st = self.st();
            if !st.connected || st.transport.should_force_tcp() {
                return;
            }
        }
        if let Some(u) = self.udp() {
            u.send(packet);
        }
    }

    fn send_tcp_ping(&self, timestamp_us: u64) {
        let stats = self.udp().map(|u| u.stats()).unwrap_or_default();
        let mut ping = proto::Ping {
            timestamp: Some(timestamp_us),
            good: Some(stats.good as u32),
            late: Some(stats.late as u32),
            lost: Some(stats.lost as u32),
            ..Default::default()
        };
        {
            let st = self.st();
            ping.resync = Some(st.crypt.resync_count());
            st.ping_stats.fill_ping(&mut ping);
        }
        let mut body = ping.encode_to_vec();
        body.extend_from_slice(&self.ping_extras());
        self.send_tcp(msg::PING, body);
    }

    fn send_voice(&self, packet: &[u8]) {
        if !self.st().connected {
            return;
        }
        if !self.voice_over_udp() {
            self.send_tunnel_voice(packet);
            return;
        }
        if self.st().transport.should_force_tcp() {
            return;
        }
        if let Some(u) = self.udp() {
            u.send(packet);
        }
    }

    /// Hands one voice packet to the writer for the TCP tunnel. Never blocks: a full queue
    /// drops the packet.
    fn send_tunnel_voice(&self, packet: &[u8]) {
        let Some(tx) = lock(&self.control).clone() else {
            return;
        };
        if !self.voice.push(packet) {
            return;
        }
        if !self.voice.pending.swap(true, Ordering::SeqCst) {
            // A full control queue means the writer is behind anyway; it drains the voice
            // queue on its next wake-up.
            if tx.try_send(Frame::Voice).is_err() {
                self.voice.pending.store(false, Ordering::SeqCst);
            }
        }
    }

    fn send_floor_datagram(&self, body: &[u8]) -> bool {
        {
            let st = self.st();
            if !st.connected || !st.crypt.is_valid() || !st.udp_refusal.may_try(self.now_ms()) {
                return false;
            }
        }
        let Some(u) = self.udp_running() else {
            return false;
        };
        u.send(&wire_udp::floor_datagram(body));
        true
    }

    // --- voice path -------------------------------------------------------------------------

    /// Whether a TX voice packet goes over UDP now: the transport allows UDP and a UDP datagram
    /// proved it fresh. Also sends the 1 s spurt ping, on either path.
    fn voice_over_udp(&self) -> bool {
        let Some(u) = self.udp_running() else {
            return false;
        };
        let now = self.now_ms();
        let age = u.last_rx_age_ms();
        let (use_udp, sw, ping) = {
            let mut st = self.st();
            if st.transport.should_force_tcp() || !st.transport.is_using_udp() {
                return false;
            }
            let use_udp = st.tx_path.use_udp(now, age);
            (use_udp, st.tx_path.last_switch(), st.tx_path.ping_due(now))
        };
        match sw {
            Switch::ToTunnel => self.log(&format!(
                "W MumlaTxPath: TX voice -> TCP tunnel: no UDP datagram for {}",
                if age < 0 {
                    "ever".to_owned()
                } else {
                    format!("{age} ms")
                }
            )),
            Switch::ToUdp => self.log(&format!(
                "I MumlaTxPath: TX voice -> UDP: datagram {age} ms ago"
            )),
            Switch::None => {}
        }
        if ping {
            self.send_udp_ping(self.elapsed_us());
        }
        use_udp
    }

    fn active_udp(&self) -> Option<Arc<UdpEngine>> {
        let u = self.udp()?;
        self.voice_over_udp().then_some(u)
    }

    fn on_voice_activity(&self, local_tx: bool) {
        let udp_running = self.udp_running().is_some();
        let promoted = {
            let mut st = self.st();
            let cs = st.connected && st.synced;
            let promoted = st.transport.on_voice_activity(cs, udp_running);
            if st.transport.is_tcp_standby() && st.transport.is_using_udp() && cs && udp_running {
                st.voice_idle =
                    Some(Instant::now() + Duration::from_secs(VOICE_UDP_IDLE_TIMEOUT_S));
                self.cv.notify_all();
            }
            promoted
        };
        if promoted {
            self.log(&format!(
                "I Voice active ({}): promoting cellular transport to UDP",
                if local_tx { "TX" } else { "RX" }
            ));
            self.send_udp_ping(self.elapsed_us());
        }
    }

    fn on_tx_press(&self) {
        if !self.connected_and_synced() {
            return;
        }
        let was_idle_standby = {
            let st = self.st();
            st.transport.should_force_tcp() && !st.transport.is_hard_tcp_only()
        };
        self.on_voice_activity(true); // standby IDLE -> VOICE_UDP sends its own ping
        let udp = self.udp();
        let age = udp.as_ref().map_or(-1, |u| u.last_rx_age_ms());
        let now = self.now_ms();
        let (fresh, force, using, state) = {
            let mut st = self.st();
            let fresh = st.tx_path.on_press(now, age);
            (
                fresh,
                st.transport.should_force_tcp(),
                st.transport.is_using_udp(),
                st.transport.state(),
            )
        };
        let promoted = was_idle_standby && !force;
        if !force && udp.as_ref().is_some_and(|u| u.is_running()) {
            if !promoted {
                self.send_udp_ping(self.elapsed_us());
            }
            self.log(&format!(
                "I MumlaTxPath: press: last UDP datagram {}; spurt starts on {} (transport {state})",
                if age < 0 {
                    "never".to_owned()
                } else {
                    format!("{age} ms ago")
                },
                if fresh && using { "UDP" } else { "the TCP tunnel" }
            ));
        } else {
            self.log(&format!(
                "I MumlaTxPath: press: TCP only (transport {state}{})",
                if udp.is_none() { ", no UDP socket" } else { "" }
            ));
        }
    }

    fn on_remote_floor_taken(&self) {
        if !self.connected_and_synced() {
            return;
        }
        let was_idle_standby = {
            let st = self.st();
            st.transport.should_force_tcp() && !st.transport.is_hard_tcp_only()
        };
        self.on_voice_activity(false);
        let force = self.st().transport.should_force_tcp();
        let promoted = was_idle_standby && !force;
        if !promoted && !force && self.udp_running().is_some() {
            self.send_udp_ping(self.elapsed_us());
        }
    }

    fn on_remote_talk_state(&self, session: u32, talking: bool) {
        let now = self.now_ms();
        let mut st = self.st();
        let any = st.rx_ping.on_talk_state(session, talking, now);
        if any && st.next_rx_ping.is_none() && st.connected && st.synced {
            st.next_rx_ping = Some(Instant::now() + Duration::from_millis(RX_PING_INTERVAL_MS));
            self.cv.notify_all();
        } else if !any {
            st.next_rx_ping = None;
        }
    }

    fn on_tx_talk(&self, talking: bool) {
        if !talking {
            self.st().tx_path.on_spurt_end();
            return;
        }
        let Some(u) = self.udp_running() else {
            return;
        };
        let age = u.last_rx_age_ms();
        let now = self.now_ms();
        let ping = {
            let mut st = self.st();
            if st.transport.should_force_tcp() {
                return;
            }
            st.tx_path.on_talk_start_without_press(now, age)
        };
        if ping {
            self.send_udp_ping(self.elapsed_us());
        }
    }

    fn set_tcp_standby(&self, on: bool) {
        let udp_running = self.udp_running().is_some();
        let action = {
            let mut st = self.st();
            if st.transport.is_tcp_standby() == on {
                return;
            }
            let cs = st.connected && st.synced;
            st.transport.set_tcp_standby(on, cs, udp_running)
        };
        self.log(&format!(
            "I Cellular TCP standby {}",
            if on { "enabled" } else { "disabled" }
        ));
        self.klog(&format!("STANDBY {on}"));
        match action {
            StandbyTransition::SwitchToTcp => {
                self.st().voice_idle = None;
                self.enable_force_tcp();
            }
            StandbyTransition::PromoteToUdp => {
                self.st().voice_idle = None;
                self.send_udp_ping(self.elapsed_us());
            }
            StandbyTransition::None => {}
        }
    }

    fn set_ping_interval(&self, seconds: u32) {
        let clamped = clamp_ping_interval_s(seconds);
        let reschedule = {
            let mut st = self.st();
            if st.ping_interval_s == clamped {
                return;
            }
            st.ping_interval_s = clamped;
            if st.synced {
                // Count the time already idle since the last ping, so switching intervals never
                // leaves a gap longer than the new interval.
                let full = u64::from(clamped) * 1000;
                let since = st.last_ping_tick.map_or(0, |t| {
                    u64::try_from(t.elapsed().as_millis()).unwrap_or(u64::MAX)
                });
                let initial = full.saturating_sub(since).min(full);
                st.next_ping = Some(Instant::now() + Duration::from_millis(initial));
                self.cv.notify_all();
                Some(initial)
            } else {
                None
            }
        };
        if let Some(c) = lock(&self.chan).clone() {
            c.set_read_timeout(Duration::from_millis(tcp_read_timeout_ms(clamped)));
        }
        self.log(&format!("I Updated keepalive ping interval to {clamped}s"));
        self.klog(&format!("INTERVAL {clamped}s"));
        if let Some(initial) = reschedule {
            self.notify_next_heartbeat(initial, clamped);
        }
    }

    // --- liveness ---------------------------------------------------------------------------

    /// `restart`: a probe still waiting for its pong starts over (the network under it changed).
    fn probe_network(&self, restart: bool) {
        let now_us = self.elapsed_us();
        {
            let mut st = self.st();
            if !(st.connected && st.synced) {
                return;
            }
            let token = st.pong_token;
            if !restart && st.probe.is_some_and(|(_, baseline)| baseline == token) {
                return;
            }
            st.probe = Some((
                Instant::now() + Duration::from_millis(NETWORK_PROBE_TIMEOUT_MS),
                token,
            ));
            self.cv.notify_all();
        }
        let cause = if restart {
            "Triggering rapid network switch ping probe"
        } else {
            "No answer to a PTT press; checking the link with a ping probe"
        };
        self.log(&format!("I {cause} (timeout={NETWORK_PROBE_TIMEOUT_MS}ms)"));
        // A UDP ping (unless voice is forced onto TCP or UDP is down), then a TCP ping.
        if self.udp_running().is_some() {
            self.send_udp_ping_now(now_us);
        }
        self.send_tcp_ping(now_us);
    }

    fn ping_and_await_pong(&self, timeout: Duration) -> Option<Duration> {
        let baseline = {
            let st = self.st();
            if !(st.connected && st.synced) {
                return None;
            }
            st.pong_token
        };
        let start = Instant::now();
        self.send_tcp_ping(self.elapsed_us());
        let mut st = self.st();
        while st.pong_token == baseline {
            let left = timeout.checked_sub(start.elapsed())?;
            if left.is_zero() || st.timer_exit {
                return None;
            }
            st = self
                .cv
                .wait_timeout(st, left)
                .unwrap_or_else(PoisonError::into_inner)
                .0;
        }
        Some(start.elapsed())
    }

    fn run_timer(self: Arc<Self>) {
        loop {
            let mut st = self.st();
            if st.timer_exit {
                return;
            }
            let now = Instant::now();
            let deadlines = [
                st.login,
                st.next_ping,
                st.pong_check.map(|c| c.at),
                st.probe.map(|p| p.0),
                st.voice_idle,
                st.next_rx_ping,
            ];
            let next = deadlines.iter().flatten().min().copied();
            match next {
                Some(t) if t <= now => {}
                Some(t) => {
                    drop(self.cv.wait_timeout(st, t - now));
                    continue;
                }
                None => {
                    drop(self.cv.wait(st));
                    continue;
                }
            }
            let due = |d: Option<Instant>| d.is_some_and(|t| t <= now);
            let login = due(st.login);
            let ping = due(st.next_ping);
            let pong = due(st.pong_check.map(|c| c.at));
            let probe = st.probe.filter(|p| p.0 <= now);
            let idle = due(st.voice_idle);
            let rx = due(st.next_rx_ping);
            if ping {
                st.next_ping = Some(now + Duration::from_secs(u64::from(st.ping_interval_s)));
            }
            if probe.is_some() {
                st.probe = None;
            }
            if idle {
                st.voice_idle = None;
            }
            if rx {
                st.next_rx_ping = Some(now + Duration::from_millis(RX_PING_INTERVAL_MS));
            }
            drop(st);
            if login {
                self.fatal(DisconnectReason::ConnectTimeout, "Login timed out");
                return;
            }
            if let Some((_, baseline)) = probe {
                self.probe_timeout(baseline);
            }
            if pong {
                self.pong_overdue();
            }
            if ping {
                self.ping_tick();
            }
            if idle {
                self.voice_idle_timeout();
            }
            if rx {
                self.rx_ping_tick();
            }
        }
    }

    fn probe_timeout(&self, baseline: u64) {
        let fail = {
            let mut st = self.st();
            let fail = st.connected && st.synced && st.pong_token == baseline;
            if fail {
                st.ping_timeouts += 1;
            }
            fail
        };
        if fail {
            self.log("W Ping probe timed out; forcing reconnect.");
            self.fatal(DisconnectReason::NetworkLost, "Ping probe timed out");
        }
    }

    /// The keepalive tick: watchdog, UDP liveness, then the pings.
    fn ping_tick(&self) {
        let (interval, standby, force, missed_shown) = {
            let mut st = self.st();
            if !(st.connected && st.synced) {
                return;
            }
            st.last_ping_tick = Some(Instant::now());
            let missed = st.missed_tcp_pings + u32::from(st.awaiting_tcp_pong);
            (
                st.ping_interval_s,
                st.transport.is_tcp_standby(),
                st.transport.should_force_tcp(),
                missed,
            )
        };
        self.notify_next_heartbeat(u64::from(interval) * 1000, interval);
        self.klog(&format!(
            "PING cfg={interval}s standby={standby} forceTcp={force} missed={missed_shown}"
        ));
        // TCP watchdog: a half-open socket across Wi-Fi/4G handoffs.
        let timed_out = {
            let mut st = self.st();
            if st.awaiting_tcp_pong {
                st.missed_tcp_pings += 1;
                let missed = st.missed_tcp_pings;
                if missed >= MAX_MISSED_TCP_PINGS {
                    st.ping_timeouts += 1;
                }
                Some(missed)
            } else {
                None
            }
        };
        if let Some(missed) = timed_out {
            self.log(&format!("W TCP ping watchdog: missed pong count={missed}"));
            if missed >= MAX_MISSED_TCP_PINGS {
                self.fatal(
                    DisconnectReason::PingTimeout,
                    &format!("Server ping timeout ({missed} missed pings)"),
                );
                return;
            }
        }
        let t = self.elapsed_us();
        if !self.st().transport.should_force_tcp() {
            let fell_back = self.st().transport.on_udp_ping_tick_check_fallback();
            if fell_back {
                self.enable_force_tcp();
                self.log("W UDP ping timeout; falling back to TCP tunnel");
                self.warning("UDP link lost. Switching to TCP mode.");
            }
            if self.udp_running().is_some() {
                self.st().transport.mark_udp_ping_sent();
                self.send_udp_ping_now(t);
            }
        }
        {
            let mut st = self.st();
            st.awaiting_tcp_pong = true;
            // A check still running keeps its count, or short intervals would never give up.
            if st.pong_check.is_none() {
                st.pong_check = Some(PongCheck {
                    at: Instant::now() + Duration::from_millis(PONG_TIMEOUT_MS),
                    retries: 0,
                    rx_frames: self.rx_frames.load(Ordering::Relaxed),
                });
            }
        }
        self.send_tcp_ping(t);
    }

    /// A keepalive ping got no pong in time: repeat it quickly, then end the link, instead of
    /// finding out at the next tick (minutes later in cellular standby).
    fn pong_overdue(&self) {
        let rx_frames = self.rx_frames.load(Ordering::Relaxed);
        let retry = {
            let mut st = self.st();
            if !(st.connected && st.synced) {
                return;
            }
            let Some(check) = st.pong_check.as_mut() else {
                return;
            };
            if check.rx_frames != rx_frames {
                // Frames still arrive (e.g. tunnelled voice on a congested link): wait on.
                check.rx_frames = rx_frames;
                check.at = Instant::now() + Duration::from_millis(PONG_TIMEOUT_MS);
                return;
            }
            check.at = Instant::now() + Duration::from_millis(PONG_RETRY_TIMEOUT_MS);
            check.retries += 1;
            let retry = check.retries;
            if retry > PONG_RETRIES {
                st.pong_check = None;
                st.ping_timeouts += 1;
            }
            retry
        };
        if retry > PONG_RETRIES {
            self.fatal(
                DisconnectReason::PingTimeout,
                &format!("Server ping timeout (no pong after {PONG_RETRIES} retries)"),
            );
            return;
        }
        self.klog(&format!("REPING {retry}/{PONG_RETRIES}"));
        self.send_tcp_ping(self.elapsed_us());
    }

    fn voice_idle_timeout(&self) {
        let still_active = self.host_voice_active();
        let action = {
            let mut st = self.st();
            let cs = st.connected && st.synced;
            let action = st.transport.on_voice_udp_idle_timeout(cs, still_active);
            if action == IdleTimeoutAction::Reschedule {
                st.voice_idle =
                    Some(Instant::now() + Duration::from_secs(VOICE_UDP_IDLE_TIMEOUT_S));
            }
            action
        };
        if action == IdleTimeoutAction::DemoteToTcpStandby {
            self.enable_force_tcp();
            self.log(&format!(
                "I Voice idle {VOICE_UDP_IDLE_TIMEOUT_S}s: returning to cellular TCP standby"
            ));
        }
    }

    fn rx_ping_tick(&self) {
        let now = self.now_ms();
        let send = {
            let mut st = self.st();
            if !st.rx_ping.active(now) || !(st.connected && st.synced) {
                st.next_rx_ping = None;
                return;
            }
            !st.transport.should_force_tcp()
        };
        if send && self.udp_running().is_some() {
            self.send_udp_ping(self.elapsed_us());
        }
    }

    // --- receiving --------------------------------------------------------------------------

    fn on_frame(&self, ty: u16, body: &[u8]) {
        self.rx_frames.fetch_add(1, Ordering::Relaxed);
        match ty {
            msg::UDP_TUNNEL => {
                self.on_tunnel(body);
                return;
            }
            msg::CRYPT_SETUP => {
                if let Ok(m) = proto::CryptSetup::decode(body) {
                    self.on_crypt_setup(&m);
                }
                return;
            }
            msg::PING => {
                if let Ok(m) = proto::Ping::decode(body) {
                    self.on_tcp_pong(&m);
                }
            }
            msg::SERVER_SYNC => {
                if let Ok(m) = proto::ServerSync::decode(body) {
                    self.on_server_sync(&m);
                }
            }
            msg::REJECT => {
                self.emit(Event::Message { msg_type: ty, body });
                let reason = proto::Reject::decode(body)
                    .ok()
                    .and_then(|m| m.reason)
                    .unwrap_or_else(|| "Rejected by the server".into());
                self.fatal(DisconnectReason::Reject, &reason);
                return;
            }
            msg::USER_REMOVE => {
                self.emit(Event::Message { msg_type: ty, body });
                if let Ok(m) = proto::UserRemove::decode(body) {
                    let own = self.st().session;
                    if m.session == own {
                        let reason = m.reason.unwrap_or_else(|| "Removed by the server".into());
                        self.fatal(DisconnectReason::UserRemove, &reason);
                    }
                }
                return;
            }
            _ => {}
        }
        self.emit(Event::Message { msg_type: ty, body });
    }

    fn on_tunnel(&self, packet: &[u8]) {
        let opus = packet.len() >= 3 && wire_udp::packet_type(packet) == Some(wire_udp::TYPE_OPUS);
        if opus {
            self.on_voice_activity(false);
            let sink = lock(&self.sink).clone();
            if let Some(sink) = sink {
                sink.push_voice(packet);
            }
            return;
        }
        self.on_datagram(packet);
    }

    fn on_server_sync(&self, m: &proto::ServerSync) {
        // Ask the server to keep voice on TCP when we will not use UDP.
        if self.st().transport.should_force_tcp() {
            self.enable_force_tcp();
        }
        let (interval, standby) = {
            let mut st = self.st();
            st.session = m.session.unwrap_or(0);
            st.synced = true;
            st.login = None;
            st.next_ping = Some(Instant::now());
            self.cv.notify_all();
            (st.ping_interval_s, st.transport.is_tcp_standby())
        };
        self.klog(&format!(
            "SESSION synced interval={interval}s standby={standby}"
        ));
        self.notify_next_heartbeat(u64::from(interval) * 1000, interval);
        self.log(&format!(
            "I Started keepalive ping scheduler (interval={interval}s)"
        ));
        let max_bandwidth = m
            .max_bandwidth
            .and_then(|b| i32::try_from(b).ok())
            .unwrap_or(-1);
        self.emit(Event::Synchronized {
            session: m.session.unwrap_or(0),
            max_bandwidth,
        });
    }

    fn on_crypt_setup(&self, m: &proto::CryptSetup) {
        let udp = self.udp();
        let result = {
            let mut st = self.st();
            st.crypt.apply(
                udp.as_deref().map(|u| u as &dyn CryptEngine),
                m.key.as_deref(),
                m.client_nonce.as_deref(),
                m.server_nonce.as_deref(),
            )
        };
        match result {
            CryptSetupResult::Keys => {}
            CryptSetupResult::Resync(label) => self.log(&format!("I CryptSetup: {label}")),
            CryptSetupResult::Reply(iv, label) => {
                self.log(&format!("I CryptSetup: {label}"));
                self.send_msg(
                    msg::CRYPT_SETUP,
                    &proto::CryptSetup {
                        client_nonce: Some(iv.to_vec()),
                        ..Default::default()
                    },
                );
            }
        }
    }

    fn on_tcp_pong(&self, m: &proto::Ping) {
        let elapsed = self.elapsed_us();
        let rtt = elapsed.saturating_sub(m.timestamp.unwrap_or(0));
        let local_good = self.udp().map_or(0, |u| u.stats().good);
        let warn = {
            let mut st = self.st();
            st.awaiting_tcp_pong = false;
            st.missed_tcp_pings = 0;
            st.pong_check = None;
            st.pong_token += 1;
            st.remote = [
                m.good.unwrap_or(0),
                m.late.unwrap_or(0),
                m.lost.unwrap_or(0),
                m.resync.unwrap_or(0),
            ];
            st.ping_stats.record_tcp_rtt(rtt);
            let remote_good = u64::from(st.remote[0]);
            st.transport
                .evaluate_initial_udp_check(elapsed, remote_good, local_good)
        };
        self.cv.notify_all();
        self.klog(&format!("PONG rtt={}ms", rtt / 1000));
        if let Some(w) = warn {
            self.enable_force_tcp();
            self.warning(w);
        }
    }

    /// A UDP ping reply or floor datagram (from UDP or the tunnel).
    fn on_datagram(&self, plain: &[u8]) {
        match wire_udp::packet_type(plain) {
            Some(wire_udp::TYPE_PING) => {
                let Some(ts) = decode_udp_ping(plain) else {
                    return;
                };
                let rtt = self.elapsed_us().saturating_sub(ts);
                let udp_running = self.udp_running().is_some();
                let recovered = {
                    let mut st = self.st();
                    st.ping_stats.record_udp_rtt(rtt);
                    let remote_good = u64::from(st.remote[0]);
                    st.transport.on_udp_pong_received(udp_running, remote_good)
                };
                if recovered {
                    self.warning(
                        "UDP packets can be sent to and received from the server. Switching back to UDP mode.",
                    );
                }
            }
            Some(wire_udp::TYPE_FLOOR) => {
                if let Some(body) = wire_udp::floor_body(plain) {
                    self.emit(Event::Message {
                        msg_type: tcp::RUSTPTT_FLOOR,
                        body,
                    });
                }
            }
            _ => {}
        }
    }

    fn metrics(&self) -> Metrics {
        let stats = self.udp().map(|u| u.stats()).unwrap_or_default();
        let st = self.st();
        Metrics {
            tcp_rtt_us: st.ping_stats.last_tcp_rtt_us(),
            tcp_rtt_avg_us: st.ping_stats.tcp_rtt_avg_us(),
            udp_rtt_us: st.ping_stats.last_udp_rtt_us(),
            udp_rtt_avg_us: st.ping_stats.udp_rtt_avg_us(),
            using_udp: st.transport.is_using_udp() && !st.transport.should_force_tcp(),
            udp_fallbacks: st.transport.udp_fallback_count(),
            ping_timeouts: st.ping_timeouts,
            good: stats.good,
            late: stats.late,
            lost: stats.lost,
            resync: u64::from(st.crypt.resync_count()),
            rx_decrypt_errors: stats.decrypt_errors,
            remote_good: u64::from(st.remote[0]),
            remote_late: u64::from(st.remote[1]),
            remote_lost: u64::from(st.remote[2]),
        }
    }
}

impl UdpEvents for Inner {
    fn on_datagram(&self, plain: &[u8]) {
        if self.closed.load(Ordering::SeqCst) {
            return;
        }
        if self.st().udp_refusal.clear() {
            self.log("I UDP answers again after a refusal");
        }
        Inner::on_datagram(self, plain);
    }

    fn on_resync(&self) {
        // Ask the server for a fresh nonce (an empty CryptSetup).
        self.send_msg(msg::CRYPT_SETUP, &proto::CryptSetup::default());
    }

    fn on_refused(&self) {
        let (first, tunnelled) = {
            let mut st = self.st();
            let first = st.udp_refusal.on_refused(self.now_ms());
            (first, st.transport.should_force_tcp())
        };
        if !first {
            return;
        }
        self.log("W UDP port refused; voice uses the TCP tunnel until UDP answers");
        if !tunnelled {
            // The server's voice too; our next UDP ping that arrives switches it back.
            self.enable_force_tcp();
        }
    }

    fn on_socket_error(&self) {
        // Never start UDP again on this TCP connection (stale TX IV; see crypt_setup).
        self.log("W UDP connection failed; switching immediately to TCP tunnel");
        self.st().transport.on_udp_connection_error();
        if let Some(u) = lock(&self.udp).take() {
            u.stop();
        }
        self.warning("UDP connection thread failed. Falling back to TCP.");
        self.enable_force_tcp();
    }
}
