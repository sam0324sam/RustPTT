//! JNI entry points for the native UDP engine on `se.lublin.humla.audio.NativeAudio`. They only
//! convert between Java and Rust types; the engine itself is `udp_engine`.

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JLongArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong};

use crate::udp_engine::{self, PollEvent};

// `pollEvent` results below zero; Java's `UdpEngineNative.EVENT_*` must match (`java_abi` test).
pub(crate) const EVENT_RESYNC: i32 = -1;
pub(crate) const EVENT_SOCKET_ERROR: i32 = -2;
pub(crate) const EVENT_STOPPED: i32 = -3;

fn to_jboolean(b: bool) -> jboolean {
    if b { JNI_TRUE } else { JNI_FALSE }
}

/// Reads exactly 16 bytes from the start of `arr`.
fn read_block(env: &JNIEnv, arr: &JByteArray) -> Option<[u8; 16]> {
    if arr.is_null() {
        return None;
    }
    let mut buf = [0i8; 16];
    if env.get_byte_array_region(arr, 0, &mut buf).is_err() {
        let _ = env.exception_clear();
        return None;
    }
    Some(buf.map(|v| v as u8))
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
        let Ok(port) = u16::try_from(port) else {
            return 0;
        };
        if host.is_null() || port == 0 {
            return 0;
        }
        let Ok(host_java) = env.get_string(&host) else {
            let _ = env.exception_clear();
            return 0;
        };
        let host_str = host_java.to_string_lossy();
        udp_engine::connect(host_str.as_ref(), port, rx_mixer_handle)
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
        let (Some(k), Some(e), Some(d)) = (
            read_block(&env, &key),
            read_block(&env, &enc_iv),
            read_block(&env, &dec_iv),
        ) else {
            return JNI_FALSE;
        };
        to_jboolean(udp_engine::set_crypt_keys(handle, &k, &e, &d))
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
        let Some(d) = read_block(&env, &dec_iv) else {
            return JNI_FALSE;
        };
        to_jboolean(udp_engine::set_decrypt_iv(handle, &d))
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
        let Some(enc) = udp_engine::encrypt_iv(handle) else {
            return JNI_FALSE;
        };
        if env
            .set_byte_array_region(&out_enc_iv, 0, &enc.map(|v| v as i8))
            .is_err()
        {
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
        udp_engine::set_rx_mixer(handle, rx_mixer_handle);
    }));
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
        if plain_data.is_null() || plain_len == 0 || plain_len > udp_engine::MAX_PLAIN_LEN {
            return JNI_FALSE;
        }
        let mut plain_buf = [0i8; udp_engine::MAX_PLAIN_LEN];
        if env
            .get_byte_array_region(&plain_data, 0, &mut plain_buf[..plain_len])
            .is_err()
        {
            let _ = env.exception_clear();
            return JNI_FALSE;
        }
        let plain_u8 = plain_buf.map(|v| v as u8);
        to_jboolean(udp_engine::send_voice_packet(
            handle,
            &plain_u8[..plain_len],
        ))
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
        match udp_engine::poll_event(handle, timeout_ms) {
            PollEvent::Datagram(bytes) => {
                if out_ping_bytes.is_null() {
                    return 0;
                }
                let max_len = env
                    .get_array_length(&out_ping_bytes)
                    .ok()
                    .and_then(|n| usize::try_from(n).ok())
                    .unwrap_or(0);
                let copy_len = bytes.len().min(max_len);
                let i8_slice: Vec<i8> = bytes[..copy_len].iter().map(|&b| b as i8).collect();
                if copy_len > 0
                    && env
                        .set_byte_array_region(&out_ping_bytes, 0, &i8_slice)
                        .is_err()
                {
                    let _ = env.exception_clear();
                    return 0;
                }
                // copy_len <= the Java array's length, which is a jint.
                jint::try_from(copy_len).unwrap_or(0)
            }
            PollEvent::Timeout => 0,
            PollEvent::Resync => EVENT_RESYNC,
            PollEvent::SocketError => EVENT_SOCKET_ERROR,
            PollEvent::Stopped => EVENT_STOPPED,
        }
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
        if let Some(stats) = udp_engine::stats(handle)
            && env.set_long_array_region(&out_stats, 0, &stats).is_err()
        {
            let _ = env.exception_clear();
        }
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
        udp_engine::last_rx_age_ms(handle)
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
        udp_engine::disconnect(handle);
    }));
}
