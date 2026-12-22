//! The RustPTT wire protocol, shared by both ends: the Android client's native library
//! (`mumla-native`, `mumla-audio`) and RustPTT-Server. Both compile this crate, so a protocol
//! change lands in one place and both sides change together.
//!
//! - [`varint`]: Mumble's variable-length integers (not protobuf varints).
//! - [`udp`]: the legacy Mumble 1.2 UDP packet layout and the RustPTT floor datagram.
//! - [`tcp`]: the RustPTT control message numbers next to Mumble's.
//! - [`timing`]: the timings one side relies on the other to keep.
//!
//! No dependencies and no allocation on the paths the client's realtime threads use.

pub mod tcp;
pub mod timing;
pub mod udp;
pub mod varint;
