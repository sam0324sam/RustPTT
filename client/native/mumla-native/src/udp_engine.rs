//! The UDP voice engines the TX engine sends through, by handle. The engine itself (socket,
//! OCB crypt, RX thread) lives in `rustptt_link::udp`; a link registers its engine here once
//! (see `jni_link`) so `LinkNative.activeUdpHandle` can hand Java a handle that the AAudio TX
//! callback resolves without JNI.

use std::sync::Arc;

use rustptt_link::UdpEngine;

use crate::jni_support::GenTable;

static UDP_ENGINES: GenTable<Arc<UdpEngine>> = GenTable::new();

/// Registers `engine`; returns its handle (0 on failure).
pub(crate) fn register(engine: Arc<UdpEngine>) -> i64 {
    UDP_ENGINES.insert(engine)
}

/// Forgets `handle`; later sends with it do nothing. The engine is stopped by its link.
pub(crate) fn unregister(handle: i64) {
    drop(UDP_ENGINES.take(handle));
}

/// Encrypts and sends a plaintext Mumble UDP packet through engine `handle` (zero JNI, no
/// allocation: safe on the audio callback).
// Only the Android AAudio TX path sends voice from native code.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn send_voice_packet(handle: i64, plain_data: &[u8]) -> bool {
    if handle <= 0 || plain_data.is_empty() || plain_data.len() > rustptt_link::MAX_PLAIN_LEN {
        return false;
    }
    UDP_ENGINES
        .with_ref(handle, |engine| engine.send(plain_data))
        .unwrap_or(false)
}
