//! JNI entry points for the RX mixer and the Android AAudio input/output engines on
//! `se.lublin.humla.audio.NativeAudio`.

use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JShortArray};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jfloat, jint, jlong};

use mumla_audio::replay::{MAX_REPLAY_SAMPLES, ReplayPlayer, ReplayStep};

use crate::jni_support::{HandleTable, with_read_bytes, with_short_scratch};
use crate::rx_mixer_registry;

static AAUDIO_OUTPUTS: HandleTable<crate::aaudio_engine::AaudioOutputEngine> = HandleTable::new();
static AAUDIO_INPUTS: HandleTable<crate::aaudio_engine::AaudioInputEngine> = HandleTable::new();
static REPLAY_PLAYERS: HandleTable<ReplayPlayer> = HandleTable::new();

// Mirrored by `RxEngineNative.REPLAY_*`; checked in `java_abi`.
pub(crate) const REPLAY_NOTHING: jlong = 0;
pub(crate) const REPLAY_LIVE: jlong = -1;
pub(crate) const REPLAY_DONE: jint = 0;
pub(crate) const REPLAY_INTERRUPTED: jint = -1;

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    requested_samples: jint,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(req_usize) = usize::try_from(requested_samples) else {
            return 0;
        };
        rx_mixer_registry::create(req_usize)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerPushPacket`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerPushPacket<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session: jint,
    flags: jint,
    seq: jint,
    payload: JByteArray<'local>,
    offset: jint,
    len: jint,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if payload.is_null() || len <= 0 || offset < 0 {
            return;
        }
        let _ = with_read_bytes(&env, &payload, offset, len, |bytes| {
            rx_mixer_registry::push_packet(handle, session, (flags & 0xFF) as u8, seq, bytes);
        });
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerMixFrame`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerMixFrame<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_pcm: JShortArray<'local>,
    requested_samples: jint,
    out_talk_events: JIntArray<'local>,
    out_stats: JLongArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(slot) = rx_mixer_registry::get(handle) else {
            return -1;
        };
        let Ok(req_usize) = usize::try_from(requested_samples) else {
            return -1;
        };
        if req_usize == 0 || out_pcm.is_null() {
            return -1;
        }
        let mut events: Vec<(i32, u8)> = Vec::new();
        let (has_audio, missing_frames, decode_avg_us) = with_short_scratch(req_usize, |out_buf| {
            let Ok(mut engine) = slot.engine.lock() else {
                return (false, 0u64, 0u64);
            };
            let ok = engine.mix_next_frame(out_buf, &mut events);
            let missing = engine.jitter_missing_frames();
            let avg_us = engine.decode_avg_us();
            drop(engine);
            if ok
                && env
                    .set_short_array_region(&out_pcm, 0, &out_buf[..req_usize])
                    .is_err()
            {
                let _ = env.exception_clear();
                return (false, missing, avg_us);
            }
            (ok, missing, avg_us)
        });

        if !out_stats.is_null() {
            let stats = [
                i64::try_from(missing_frames).unwrap_or(i64::MAX),
                i64::try_from(decode_avg_us).unwrap_or(i64::MAX),
            ];
            if env.set_long_array_region(&out_stats, 0, &stats).is_err() {
                let _ = env.exception_clear();
            }
        }

        let mut emitted_events = 0usize;
        if !events.is_empty() && !out_talk_events.is_null() {
            let max_ints = env
                .get_array_length(&out_talk_events)
                .ok()
                .and_then(|n| usize::try_from(n).ok())
                .unwrap_or(0);
            let max_events = (max_ints / 2).min(events.len()).min(16);
            if max_events > 0 {
                let mut flat = [0i32; 32];
                for (i, &(sid, st)) in events.iter().take(max_events).enumerate() {
                    flat[i * 2] = sid;
                    flat[i * 2 + 1] = i32::from(st);
                }
                if env
                    .set_int_array_region(&out_talk_events, 0, &flat[..max_events * 2])
                    .is_err()
                {
                    let _ = env.exception_clear();
                } else {
                    emitted_events = max_events;
                }
            }
        }

        if has_audio {
            jint::try_from(emitted_events).unwrap_or(0)
        } else if emitted_events > 0 {
            -1 - jint::try_from(emitted_events).unwrap_or(0)
        } else {
            -1
        }
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerWaitForAudio`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerWaitForAudio<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    timeout_ms: jlong,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(slot) = rx_mixer_registry::get(handle) else {
            return 0;
        };
        let Ok(mut pending) = slot.wake_lock.lock() else {
            return 0;
        };
        if *pending {
            *pending = false;
            return 1;
        }
        let mut guard = if timeout_ms <= 0 {
            match slot.wake_cv.wait(pending) {
                Ok(res) => res,
                Err(poisoned) => poisoned.into_inner(),
            }
        } else {
            let ms = u64::try_from(timeout_ms).unwrap_or(100);
            match slot
                .wake_cv
                .wait_timeout(pending, Duration::from_millis(ms))
            {
                Ok((res, _)) => res,
                Err(poisoned) => poisoned.into_inner().0,
            }
        };
        let woke = *guard;
        *guard = false;
        u8::from(woke)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerNotifyAudio`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerNotifyAudio<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        rx_mixer_registry::notify(handle);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerSetTonesEnabled`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerSetTonesEnabled<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    enabled: jboolean,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if let Some(slot) = rx_mixer_registry::get(handle)
            && let Ok(mut engine) = slot.engine.lock()
        {
            engine.set_rx_tones_enabled(enabled != 0);
        }
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerPlayLocalTone`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerPlayLocalTone<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    tone_type: jint,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(slot) = rx_mixer_registry::get(handle) else {
            return 0;
        };
        let Ok(mut engine) = slot.engine.lock() else {
            return 0;
        };
        if !engine.play_local_tone(tone_type) {
            return 0;
        }
        drop(engine);
        if tone_type != 0 {
            rx_mixer_registry::notify(handle);
        }
        1
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerPlayMop1`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerPlayMop1<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    packed_clips: JByteArray<'local>,
    gain: jfloat,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if packed_clips.is_null() {
            return 0;
        }
        let Some(slot) = rx_mixer_registry::get(handle) else {
            return 0;
        };
        let Ok(bytes) = env.convert_byte_array(&packed_clips) else {
            return 0;
        };
        let Ok(mut engine) = slot.engine.lock() else {
            return 0;
        };
        let dur_ms = engine.play_local_mop1_packed(&bytes, gain);
        drop(engine);
        if dur_ms > 0 {
            rx_mixer_registry::notify(handle);
        }
        jint::try_from(dur_ms).unwrap_or(0)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeLedSetState`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeLedSetState<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    state: jint,
    force: jboolean,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        u8::from(crate::hardware_led::set_state(state, force != 0))
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerEndSessionOnIdle`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerEndSessionOnIdle<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session: jint,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let marked = match rx_mixer_registry::get(handle) {
            Some(slot) => match slot.engine.lock() {
                Ok(mut engine) => engine.end_session_on_idle(session),
                Err(_) => false,
            },
            None => false,
        };
        if marked {
            rx_mixer_registry::notify(handle);
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerClear`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerClear<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if let Some(slot) = rx_mixer_registry::get(handle)
            && let Ok(mut engine) = slot.engine.lock()
        {
            engine.clear();
        }
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        rx_mixer_registry::destroy(handle);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeReplayOpen`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeReplayOpen<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let serial = {
            let Ok(store) = rx_mixer_registry::REPLAY.lock() else {
                return REPLAY_NOTHING;
            };
            if store.is_live() {
                return REPLAY_LIVE;
            }
            if store.is_empty() {
                return REPLAY_NOTHING;
            }
            store.serial()
        };
        ReplayPlayer::new(serial).map_or(REPLAY_NOTHING, |p| REPLAY_PLAYERS.insert(p))
    }))
    .unwrap_or(REPLAY_NOTHING)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeReplayRead`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeReplayRead<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_pcm: JShortArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if out_pcm.is_null() {
            return REPLAY_INTERRUPTED;
        }
        let mut pcm = [0i16; MAX_REPLAY_SAMPLES];
        match REPLAY_PLAYERS.with(handle, |p| p.next(&rx_mixer_registry::REPLAY, &mut pcm)) {
            Some(ReplayStep::Samples(n)) => {
                if env.set_short_array_region(&out_pcm, 0, &pcm[..n]).is_err() {
                    let _ = env.exception_clear();
                    return REPLAY_INTERRUPTED;
                }
                jint::try_from(n).unwrap_or(REPLAY_INTERRUPTED)
            }
            Some(ReplayStep::Done) => REPLAY_DONE,
            Some(ReplayStep::Interrupted) | None => REPLAY_INTERRUPTED,
        }
    }))
    .unwrap_or(REPLAY_INTERRUPTED)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeReplayClose`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeReplayClose<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        REPLAY_PLAYERS.remove(handle);
    }));
}

// =========================================================================
// Native AAudio Low-Latency Output (Android API 26+)
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    rx_handle: jlong,
    usage: jint,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(slot) = rx_mixer_registry::get(rx_handle) else {
            return 0;
        };
        let Some(engine) = crate::aaudio_engine::AaudioOutputEngine::create(slot, usage) else {
            return 0;
        };
        AAUDIO_OUTPUTS.insert(engine)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputStart`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputStart<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        u8::from(AAUDIO_OUTPUTS.with(handle, |e| e.start()).unwrap_or(false))
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputStop`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _ = AAUDIO_OUTPUTS.with(handle, |e| e.stop());
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputPollEvents`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputPollEvents<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    timeout_ms: jlong,
    out_talk_events: JIntArray<'local>,
    out_stats: JLongArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some((events, active, disconnected, stats)) =
            AAUDIO_OUTPUTS.with(handle, |e| e.poll_events(timeout_ms))
        else {
            return jint::MIN;
        };
        if !out_stats.is_null() && env.set_long_array_region(&out_stats, 0, &stats).is_err() {
            let _ = env.exception_clear();
        }
        let mut emitted = 0usize;
        if !events.is_empty() && !out_talk_events.is_null() {
            let max_ints = env
                .get_array_length(&out_talk_events)
                .ok()
                .and_then(|n| usize::try_from(n).ok())
                .unwrap_or(0);
            let max_events = (max_ints / 2).min(events.len()).min(16);
            if max_events > 0 {
                let mut flat = [0i32; 32];
                for (i, &(sid, st)) in events.iter().take(max_events).enumerate() {
                    flat[i * 2] = sid;
                    flat[i * 2 + 1] = i32::from(st);
                }
                if env
                    .set_int_array_region(&out_talk_events, 0, &flat[..max_events * 2])
                    .is_err()
                {
                    let _ = env.exception_clear();
                } else {
                    emitted = max_events;
                }
            }
        }
        if disconnected {
            return jint::MIN;
        }
        if active {
            jint::try_from(emitted).unwrap_or(0)
        } else {
            -1 - jint::try_from(emitted).unwrap_or(0)
        }
    }))
    .unwrap_or(jint::MIN)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        AAUDIO_OUTPUTS.remove(handle);
    }));
}

// =========================================================================
// Native AAudio Low-Latency Input (Capture -> VoiceTxPipeline -> UDP)
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    frames_per_packet: jint,
    bitrate: jint,
    enable_rnnoise: jboolean,
    udp_handle: jlong,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(fpp) = usize::try_from(frames_per_packet.max(1)) else {
            return 0;
        };
        let Some(engine) = crate::aaudio_engine::AaudioInputEngine::create(
            sample_rate,
            fpp,
            bitrate,
            enable_rnnoise != 0,
            udp_handle,
        ) else {
            return 0;
        };
        AAUDIO_INPUTS.insert(engine)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputSetConfig`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputSetConfig<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    transmitting: jboolean,
    muted: jboolean,
    target_id: jint,
    amplitude_boost: jfloat,
    udp_handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _ = AAUDIO_INPUTS.with(handle, |e| {
            e.set_config(
                transmitting != 0,
                muted != 0,
                (target_id & 0x1F) as u8,
                amplitude_boost,
                udp_handle,
            );
        });
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputStart`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputStart<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        u8::from(AAUDIO_INPUTS.with(handle, |e| e.start()).unwrap_or(false))
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputStop`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _ = AAUDIO_INPUTS.with(handle, |e| e.stop());
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputPollFallbackPacket`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputPollFallbackPacket<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_packet: JByteArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(Some(pkt)) = AAUDIO_INPUTS.with(handle, |e| e.poll_fallback_packet()) else {
            return 0;
        };
        if out_packet.is_null() {
            return 0;
        }
        let max_len = env
            .get_array_length(&out_packet)
            .ok()
            .and_then(|n| usize::try_from(n).ok())
            .unwrap_or(0);
        let copy_len = pkt.len().min(max_len);
        let i8_slice: Vec<i8> = pkt[..copy_len].iter().map(|&b| b as i8).collect();
        if copy_len > 0
            && env
                .set_byte_array_region(&out_packet, 0, &i8_slice)
                .is_err()
        {
            let _ = env.exception_clear();
            return 0;
        }
        jint::try_from(copy_len).unwrap_or(0)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputGetStats`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputGetStats<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        AAUDIO_INPUTS
            .with(handle, |e| {
                if e.is_disconnected() {
                    -1
                } else {
                    e.encode_avg_us()
                }
            })
            .unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioInputDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioInputDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        AAUDIO_INPUTS.remove(handle);
    }));
}
