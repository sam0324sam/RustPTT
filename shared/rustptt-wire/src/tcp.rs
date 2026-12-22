//! RustPTT control messages on the TLS channel. They use the Mumble framing
//! (`[type u16][length u32][protobuf]`, big-endian) with type numbers above Mumble's own;
//! the protobuf messages are defined in `shared/proto/Mumble.proto`.

/// `RustpttLocation`: location sharing (fixes, member updates, snapshots).
pub const RUSTPTT_LOCATION: u16 = 100;
/// `RustpttOta`: APK update check and download.
pub const RUSTPTT_OTA: u16 = 101;
/// `RustpttLog`: log upload and remote log requests.
pub const RUSTPTT_LOG: u16 = 102;
/// `RustpttFloor`: floor control (REQUEST / GRANTED / DENIED / RELEASE / TAKEN / IDLE ...).
/// Also sent as a UDP datagram, see [`crate::udp::TYPE_FLOOR`].
pub const RUSTPTT_FLOOR: u16 = 103;
