# Client connection core in Rust (`rustptt-link`)

Agreed in chat on 2026-12-22: move the app's connection and protocol core from Java (`humla/net`)
into Rust. Android glue, the data model and the audio device code stay in Java. Anything the app
does not use is dropped, not ported.

## Why

* The protocol now has one implementation language on both ends. The server is Rust and shares
  `shared/rustptt-wire` and `shared/proto`; the client core can use the same crates and the same
  generated `prost` types instead of mirrored Java constants.
* The real client core can be tested against the real server on a PC (`cargo test`), including
  reconnects, the TCP/UDP switch and the UDP crypto, without a radio.
* The voice hot path was already Rust. With the core in Rust, UDP and tunnelled voice never cross
  into Java at all.

Not a goal: speed (control traffic is a few messages a second), or new behaviour. Every
keepalive, transport and floor rule keeps its current values; this is a port, not a redesign.

## Layout

```
client/native/
  rustptt-link/          NEW. Pure Rust, no JNI, no Android: builds and tests on any host.
    build.rs             prost types from shared/proto/Mumble.proto (as the server does)
    src/lib.rs           public API: Link, LinkConfig, Host, VoiceSink, Event, Metrics, Probe
    src/tls.rs           TCP connect (10 s), rustls client that accepts any server certificate
    src/frame.rs         6-byte TCP framing (type u16, length u32), max 8 MiB
    src/udp.rs           UDP socket + OCB2-AES128 crypt state + RX thread (moved from
                         mumla-native/src/udp_engine.rs; voice goes to a VoiceSink)
    src/crypt_setup.rs   CryptSetup handling (was CryptSession + UdpStartGuard)
    src/transport.rs     TransportController + UdpTxPath + RxUdpPing state machines
    src/keepalive.rs     ping schedule, missed-pong watchdog, LivenessProber, PingStats,
                         UDP ping codec
    src/probe.rs         the second "keepalive probe" connection (was KeepaliveProbe)
    src/link.rs          the connection itself: threads, message routing, events
  mumla-native/
    src/jni_link.rs      NEW. JNI for LinkNative + ProbeNative; Host and VoiceSink impls
                         (VoiceSink = the existing rx mixer registry)
    src/udp_engine.rs    becomes a thin handle table over rustptt_link::udp so the TX engine's
                         "native UDP handle" keeps working unchanged
server/rustptt-server/tests/client_link.rs
                         NEW. Integration test: the real rustptt-link client against the real
                         server, in process (run through server/cargo-linux.sh like every
                         server test).
```

`rustptt-link` depends on `rustptt-wire`, `ocb-aes128-rs`, `prost`, `rustls` (ring, tls12),
`socket2`. Plain `std::thread`s, no async runtime: the client has one connection and a handful
of timers, and the `.so` stays small.

## What moves, what stays, what goes

| Java today | After |
|---|---|
| `HumlaTCP`, `HumlaNetworkThread`, `HumlaSSLSocketFactory` | `tls.rs`, `frame.rs`, `link.rs` |
| `HumlaUDP`, `CryptSession`, `CryptState`, `UdpStartGuard`, `OcbAes128Native` (Java side) | `udp.rs`, `crypt_setup.rs` |
| `TransportController`, `UdpTxPath`, `RxUdpPing` | `transport.rs` |
| `LivenessProber`, `PingStats`, `UdpPingCodec`, `PacketBuffer`, ping/watchdog code in `HumlaConnection` | `keepalive.rs` |
| `KeepaliveProbe` (socket part) | `probe.rs` |
| `HumlaConnection` | stays as a thin Java facade over `LinkNative` (same methods HumlaService uses) |
| `KeepaliveTuner`, `KeepaliveLearner`, `KeepaliveLog` | stay in Java: carrier policy, SharedPreferences, log file |
| `RustpttPingAttacher` | stays in Java; its output is handed to Rust as bytes (see Ping extras) |
| `TcpMessageTable`, `HumlaTCPMessageType`, listeners, `ModelHandler`, model | stay in Java |
| Tor (`useTor`, SOCKS) | removed: no UI sets it |
| DNS SRV lookup (`Server.getSrvHost/Port`) | removed: servers are plain host:port |
| Java UDP voice route (`HumlaUDPMessageListener.messageVoiceData` → `AudioOutput.queueVoiceData`) | removed: all voice goes to the native rx mixer |

## Threads

* **link thread**: connect, TLS handshake, then reads frames until the connection ends.
* **writer**: frames go through a bounded channel to one writer thread, so the audio thread never
  blocks on the socket.
  Voice tunnel frames are written without per-packet allocation (a reused buffer).
* **timer thread**: one thread runs every deadline (ping tick, missed-pong check, voice-UDP idle
  return, RX ping, liveness probe timeout), with a condvar wait on the next deadline.
* **UDP RX thread**: as today in `udp_engine.rs`.

Events reach Java through `Host::on_event`, called from those threads. The JNI host attaches each
thread to the JVM once, as a daemon, and the Java side posts to the main thread where it did
before.

## API (Rust)

```rust
pub struct LinkConfig {
    pub host: String,
    pub port: u16,
    pub force_tcp: bool,           // user setting "TCP only": never open UDP
    pub ping_interval_s: u32,      // initial; later set_ping_interval()
    pub tcp_standby: bool,         // initial cellular TCP standby
}

pub trait Host: Send + Sync + 'static {
    fn on_event(&self, ev: Event<'_>);
    /// Serialized `MumbleProto.Ping` holding only the RustPTT fields (fixes, health). It is
    /// appended to each TCP ping Rust builds (protobuf concatenation = merge). Empty = none.
    fn ping_extras(&self) -> Vec<u8>;
    /// True while TX or RX voice is active (for the voice-UDP idle return).
    fn voice_active(&self) -> bool;
}

pub trait VoiceSink: Send + Sync + 'static {
    /// One plain Opus voice packet (UDP header byte first), from UDP or the TCP tunnel.
    fn push_voice(&self, packet: &[u8]);
}

pub enum Event<'a> {
    Connected,                                   // TLS up; Java sends Version + Authenticate
    Synchronized { session: u32, max_bandwidth: i32 },
    Message { msg_type: u16, body: &'a [u8] },   // every TCP message except UDPTunnel voice,
                                                 // plus floor messages that came over UDP
                                                 // (msg_type = RustpttFloor)
    NextHeartbeat { delay_ms: u64, interval_s: u32 },
    Warning(&'a str),
    Log { keepalive: bool, line: &'a str },
    Disconnected { reason: DisconnectReason, message: &'a str },   // exactly once
}

impl Link {
    pub fn connect(cfg, host: Arc<dyn Host>, sink: Option<Arc<dyn VoiceSink>>) -> Link;
    pub fn send(&self, msg_type: u16, body: &[u8]);       // any control message
    pub fn send_voice(&self, packet: &[u8]);              // decides UDP or tunnel (UdpTxPath)
    pub fn send_floor_datagram(&self, body: &[u8]) -> bool;
    pub fn active_udp(&self) -> Option<UdpHandle>;        // for the native TX engine
    pub fn set_voice_sink(&self, sink: Option<Arc<dyn VoiceSink>>);
    pub fn set_ping_interval(&self, s: u32);
    pub fn set_tcp_standby(&self, on: bool);
    pub fn on_voice_activity(&self, local_tx: bool);
    pub fn on_tx_press(&self);
    pub fn on_tx_talk(&self, talking: bool);
    pub fn on_remote_floor_taken(&self);
    pub fn on_remote_talk_state(&self, session: u32, talking: bool);
    pub fn ping_now(&self);
    pub fn probe_network(&self);                          // 3 s pong or NETWORK_LOST
    pub fn ping_and_await_pong(&self, timeout: Duration) -> Option<Duration>;
    pub fn metrics(&self) -> Metrics;
    pub fn disconnect(&self);                             // no Disconnected event after this
}
```

`DisconnectReason` keeps the Java `HumlaDisconnectReason` names so the reconnect policy in
`HumlaService` does not change.

## Java facade

`HumlaConnection` keeps the methods `HumlaService`, `AudioHandler` and the app call, and
forwards them to `LinkNative` (static native methods taking the link handle). Its
`HumlaConnectionListener`, `HeartbeatListener`, TCP message handlers and
`RustpttPingAttacher` stay. `KeepaliveTuner` gets its probe from `ProbeNative`.

## Tests

* Each ported state machine keeps its Java unit tests, rewritten as Rust unit tests with the same
  cases (`TransportControllerTest`, `TransportStateMachineTest`, `UdpTxPathTest`,
  `RxUdpPingTest`, `LivenessProberTest`, `PingStatsTest`, `UdpPingCodecTest`,
  `UdpStartGuardTest`, `CryptSessionTest`). The Java tests for deleted classes go.
* `server/rustptt-server/tests/client_link.rs` runs the real client against the real server:
  connect and sync; ping and pong with crypt stats; UDP voice both ways between two links; TCP
  tunnel when UDP is blocked and the switch back; TCP standby and promotion on PTT; floor over
  UDP; server restart/kill → one `Disconnected`, then reconnect; the keepalive probe connection.
* Gradle unit tests, lint and the APK build stay green; then both radios.

## JNI contract (fixed; Java and Rust are written against it in parallel)

Package `se.lublin.humla.net`. Handles are `long`, 0 = none. All methods are safe on a freed or
zero handle (no-op / false / 0 / -1).

```java
final class LinkNative {
    /** Starts connecting on a Rust thread and returns at once; callbacks report progress. */
    static native long connect(String host, int port, boolean forceTcp, int pingIntervalS,
                               boolean tcpStandby, LinkCallbacks callbacks);
    static native void setRxMixer(long link, long rxMixerHandle);       // 0 = no sink
    static native void send(long link, int msgType, byte[] body, int length);
    static native void sendVoice(long link, byte[] packet, int length); // UDP or TCP tunnel
    static native boolean sendFloorDatagram(long link, byte[] body, int length);
    static native long activeUdpHandle(long link); // udp engine handle for TxEngineNative, or 0
                                                   // when TX voice must use the tunnel now
    static native void setPingInterval(long link, int seconds);
    static native void setTcpStandby(long link, boolean on);
    static native void onVoiceActivity(long link, boolean localTx);
    static native void onTxPress(long link);
    static native void onTxTalk(long link, boolean talking);
    static native void onRemoteFloorTaken(long link);
    static native void onRemoteTalkState(long link, int session, boolean talking);
    static native void pingNow(long link);
    static native void probeNetwork(long link);
    static native long pingAndAwaitPongMs(long link, long timeoutMs);   // -1 = no pong
    static native boolean isUsingUdp(long link);
    static native boolean isTcpStandby(long link);
    static native int pingIntervalS(long link);
    /** out.length >= METRICS_LEN; see the index constants below. */
    static native void metrics(long link, long[] out);
    /** Stops everything and frees the handle. No callback runs after this returns. */
    static native void disconnect(long link);

    static final int M_TCP_RTT_US = 0, M_TCP_RTT_AVG_US = 1, M_UDP_RTT_US = 2,
            M_UDP_RTT_AVG_US = 3, M_USING_UDP = 4, M_UDP_FALLBACKS = 5, M_PING_TIMEOUTS = 6,
            M_GOOD = 7, M_LATE = 8, M_LOST = 9, M_RESYNC = 10, M_RX_DECRYPT_ERRORS = 11,
            M_REMOTE_GOOD = 12, M_REMOTE_LATE = 13, M_REMOTE_LOST = 14, METRICS_LEN = 15;
}

/** Called on Rust threads (attached to the JVM as daemons), never on the main thread. */
interface LinkCallbacks {
    void onConnected();
    void onSynchronized(int session, int maxBandwidth);           // -1 = not sent
    void onMessage(int msgType, byte[] body);                      // fresh array each call
    void onNextHeartbeat(long delayMs, int intervalS);
    void onWarning(String text);
    void onLog(boolean keepalive, String line);
    /** Exactly once per link unless disconnect() was called first. reason = a
     *  HumlaException.HumlaDisconnectReason name, e.g. "PING_TIMEOUT". */
    void onDisconnected(String reason, String message);
    byte[] pingExtras();                                           // null or empty = none
    boolean isVoiceActive();
}

final class ProbeNative {
    /** > 0 handle; 0 = server does not support probing; -1 = could not connect. */
    static native long open(String host, int port, int timeoutMs);
    static native int serverTimeoutS(long probe);
    static native long ping(long probe, int timeoutMs);            // rtt ms, -1 = dead
    static native void close(long probe);
}
```

The Rust JNI layer caches the callback object as a global ref and the method IDs once per link.
`java_abi.rs` checks these signatures and the `METRICS_LEN`/index constants against the Java
source, like the other native classes.
