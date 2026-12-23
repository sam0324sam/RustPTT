//! The Android client's connection to RustPTT-Server, in pure Rust: the TLS control channel,
//! the OCB2-AES128 UDP voice channel, the keepalive schedule and the TCP/UDP transport rules.
//! Ported from the Java client (`humla/net`) with every value and rule unchanged; no JNI and no
//! Android, so the real client is tested against the real server on any host
//! (`server/rustptt-server/tests/client_link.rs`).
//!
//! The app talks to it through [`Link`] and receives [`Event`]s on a [`Host`]; received voice
//! goes straight to a [`VoiceSink`]. `mumla-native` wraps both for Java.

mod crypt;
mod crypt_setup;
pub mod keepalive;
mod link;
#[cfg(test)]
mod link_tests;
pub mod probe;
mod tls;
pub mod transport;
pub mod udp;

pub use link::{Link, LinkConfig, Metrics};
pub use probe::Probe;
pub use udp::{MAX_PLAIN_LEN, UdpEngine};

/// The generated `MumbleProto` messages (`shared/proto/Mumble.proto`).
#[allow(clippy::all, missing_docs)]
pub mod proto {
    include!(concat!(env!("OUT_DIR"), "/mumble_proto.rs"));
}

/// Mumble TCP message type numbers the link itself reads or writes. RustPTT's own numbers are in
/// [`rustptt_wire::tcp`].
pub mod msg {
    pub const VERSION: u16 = 0;
    pub const UDP_TUNNEL: u16 = 1;
    pub const AUTHENTICATE: u16 = 2;
    pub const PING: u16 = 3;
    pub const REJECT: u16 = 4;
    pub const SERVER_SYNC: u16 = 5;
    pub const USER_REMOVE: u16 = 8;
    pub const CRYPT_SETUP: u16 = 15;
    pub const CODEC_VERSION: u16 = 21;
}

/// Why a link ended. The names are those of the Java `HumlaException.HumlaDisconnectReason`,
/// which the app's reconnect policy keys on.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DisconnectReason {
    Reject,
    UserRemove,
    ConnectionError,
    OtherError,
    DnsFailed,
    ConnectTimeout,
    TlsHandshakeFailed,
    PingTimeout,
    SocketEof,
    SocketIoError,
    NetworkLost,
}

impl DisconnectReason {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Reject => "REJECT",
            Self::UserRemove => "USER_REMOVE",
            Self::ConnectionError => "CONNECTION_ERROR",
            Self::OtherError => "OTHER_ERROR",
            Self::DnsFailed => "DNS_FAILED",
            Self::ConnectTimeout => "CONNECT_TIMEOUT",
            Self::TlsHandshakeFailed => "TLS_HANDSHAKE_FAILED",
            Self::PingTimeout => "PING_TIMEOUT",
            Self::SocketEof => "SOCKET_EOF",
            Self::SocketIoError => "SOCKET_IO_ERROR",
            Self::NetworkLost => "NETWORK_LOST",
        }
    }
}

/// What the link tells the app. Delivered on the link's own threads.
#[derive(Debug)]
pub enum Event<'a> {
    /// TLS is up; the app sends Version and Authenticate now.
    Connected,
    /// ServerSync arrived. Sent right before the `Message` carrying the ServerSync itself.
    Synchronized { session: u32, max_bandwidth: i32 },
    /// A control message for the app: every TCP message except UDPTunnel and CryptSetup, plus
    /// floor messages that came over UDP (`msg_type` = RustpttFloor, 103).
    Message { msg_type: u16, body: &'a [u8] },
    /// The next keepalive heartbeat is expected `delay_ms` from now.
    NextHeartbeat { delay_ms: u64, interval_s: u32 },
    /// A user-facing transport warning (e.g. UDP blocked, switched to TCP).
    Warning(&'a str),
    /// A log line. `keepalive` lines are the keepalive log's lines as the Java client wrote
    /// them: `PING cfg=<s>s standby=<b> forceTcp=<b> missed=<n>` (Java prefixes the measured
    /// gap), `PONG rtt=<ms>ms`, `REPING <n>/<max>`, `SESSION <detail>`, `STANDBY <b>`,
    /// `INTERVAL <s>s`, `FATAL <reason>: <msg>`. Other lines start with `I `, `W ` or `E ` (level).
    Log { keepalive: bool, line: &'a str },
    /// The link ended (exactly once, unless [`Link::disconnect`] was called first). For
    /// REJECT and USER_REMOVE the `Message` with the server's reason came right before.
    Disconnected {
        reason: DisconnectReason,
        message: &'a str,
    },
}

/// The app side of a link.
pub trait Host: Send + Sync + 'static {
    fn on_event(&self, ev: Event<'_>);
    /// A serialized `MumbleProto.Ping` holding only the RustPTT fields (fixes, health),
    /// appended to each TCP ping the link builds (protobuf concatenation merges). Empty = none.
    fn ping_extras(&self) -> Vec<u8>;
    /// True while TX or RX voice is active (for the voice-UDP idle return).
    fn voice_active(&self) -> bool;
}

/// Where received voice goes.
pub trait VoiceSink: Send + Sync + 'static {
    /// One plain Mumble Opus voice packet (header byte first, as relayed by the server), from
    /// UDP or the TCP tunnel.
    fn push_voice(&self, packet: &[u8]);
}
