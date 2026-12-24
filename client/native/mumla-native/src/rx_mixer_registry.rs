//! The live `RxMixerEngine`s, by handle. Engine-level (no JNI): the JNI layer, the UDP RX thread
//! and the AAudio output all reach a mixer through here.

use std::sync::{Arc, Condvar, LazyLock, Mutex};

use mumla_audio::replay::ReplayStore;
use mumla_audio::rx_mixer::RxMixerEngine;

use crate::jni_support::GenTable;

pub(crate) struct RxMixerSlot {
    pub(crate) engine: Mutex<RxMixerEngine>,
    pub(crate) wake_lock: Mutex<bool>,
    pub(crate) wake_cv: Condvar,
}

static RX_MIXERS: GenTable<Arc<RxMixerSlot>> = GenTable::new();

/// The last thing somebody else said. One for all mixers: a reconnect makes a new mixer.
pub(crate) static REPLAY: LazyLock<Arc<Mutex<ReplayStore>>> = LazyLock::new(Arc::default);

/// Creates a mixer mixing `requested_samples` per frame; returns its handle (0 on failure).
pub(crate) fn create(requested_samples: usize) -> i64 {
    let mut engine = RxMixerEngine::new(requested_samples);
    engine.set_replay_store(REPLAY.clone());
    RX_MIXERS.insert(Arc::new(RxMixerSlot {
        engine: Mutex::new(engine),
        wake_lock: Mutex::new(false),
        wake_cv: Condvar::new(),
    }))
}

/// Wakes any waiter, then drops the mixer; later calls with `handle` find nothing.
pub(crate) fn destroy(handle: i64) {
    notify(handle);
    let _ = RX_MIXERS.take(handle);
}

pub(crate) fn get(handle: i64) -> Option<Arc<RxMixerSlot>> {
    RX_MIXERS.get(handle)
}

/// Queues one voice frame on mixer `handle` and wakes its mix loop.
pub(crate) fn push_packet(handle: i64, session: i32, flags: u8, seq: i32, payload: &[u8]) -> bool {
    let Some(slot) = get(handle) else {
        return false;
    };
    {
        let Ok(mut engine) = slot.engine.lock() else {
            return false;
        };
        engine.push_packet(session, flags, seq, payload);
    }
    wake(&slot);
    true
}

/// Wakes mixer `handle`'s mix loop.
pub(crate) fn notify(handle: i64) {
    if let Some(slot) = get(handle) {
        wake(&slot);
    }
}

fn wake(slot: &RxMixerSlot) {
    if let Ok(mut pending) = slot.wake_lock.lock() {
        *pending = true;
        slot.wake_cv.notify_all();
    }
}

/// Queues one whole relayed Opus voice packet (header byte first, as the server relays it, from
/// UDP or the TCP tunnel) on mixer `handle`. False for anything that is not Opus voice.
pub(crate) fn push_relayed(handle: i64, packet: &[u8]) -> bool {
    let Some(h) = rustptt_wire::udp::parse_relayed(packet) else {
        return false;
    };
    if h.packet_type != rustptt_wire::udp::TYPE_OPUS || h.payload_offset >= packet.len() {
        return false;
    }
    push_packet(
        handle,
        h.session as i32,
        h.context,
        h.seq as i32,
        &packet[h.payload_offset..],
    )
}
