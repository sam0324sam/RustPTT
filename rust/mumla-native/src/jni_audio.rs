//! JNI bridge for the codec objects Java still drives (Opus decoder, Speex resampler, the fused
//! VoiceTxPipeline, UDP voice header parsing) on
//! `se.lublin.humla.audio.NativeAudio` inside the unified `libmumla_native.so`.

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JShortArray};
use jni::sys::{jboolean, jint, jlong};
use mumla_audio::{
    OPUS_BAD_ARG, OpusDecoder, RESAMPLER_ERR_INVALID_ARG, SpeexResampler, VoiceTxPipeline,
    build_mumble_opus_udp_packet, parse_mumble_varint,
};

use crate::jni_support::{
    HandleTable, read_short_prefix, with_byte_scratch, with_read_bytes, with_short_scratch,
    write_byte_region, write_int_scalar, write_short_prefix,
};

static OPUS_DECODERS: HandleTable<OpusDecoder> = HandleTable::new();
static RESAMPLERS: HandleTable<SpeexResampler> = HandleTable::new();
static TX_PIPELINES: HandleTable<VoiceTxPipeline> = HandleTable::new();

// =========================================================================
// Opus Decoder
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusDecoderCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusDecoderCreate<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    channels: jint,
    out_error: JIntArray<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        match OpusDecoder::new(sample_rate, channels) {
            Ok(dec) => {
                let handle = OPUS_DECODERS.insert(dec);
                if handle == 0 {
                    write_int_scalar(&env, &out_error, 0, -7);
                } else {
                    write_int_scalar(&env, &out_error, 0, 0);
                }
                handle
            }
            Err(err) => {
                write_int_scalar(&env, &out_error, 0, err);
                0
            }
        }
    }))
    .unwrap_or(0)
}

#[allow(clippy::too_many_arguments)]
// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusDecodeShort`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusDecodeShort<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    offset: jint,
    len: jint,
    out_pcm: JShortArray<'local>,
    frame_size: jint,
    decode_fec: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return OPUS_BAD_ARG;
        };
        if frame_usize == 0 || out_pcm.is_null() {
            return OPUS_BAD_ARG;
        }
        let fec = decode_fec != 0;

        let decode_with_packet = |packet: Option<&[u8]>| -> jint {
            with_short_scratch(frame_usize, |out_buf| {
                let decoded = OPUS_DECODERS.with(handle, |dec| {
                    dec.decode_short(packet, out_buf, frame_usize, fec)
                });
                match decoded {
                    Some(Ok(samples)) => {
                        if write_short_prefix(&env, &out_pcm, &out_buf[..samples]).is_none() {
                            return OPUS_BAD_ARG;
                        }
                        jint::try_from(samples).unwrap_or(OPUS_BAD_ARG)
                    }
                    Some(Err(err)) => err,
                    None => OPUS_BAD_ARG,
                }
            })
        };

        if data.is_null() {
            decode_with_packet(None)
        } else {
            with_read_bytes(&env, &data, offset, len, |pkt| {
                decode_with_packet(Some(pkt))
            })
            .unwrap_or(OPUS_BAD_ARG)
        }
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusDecoderDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusDecoderDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        OPUS_DECODERS.remove(handle);
    }));
}

// =========================================================================
// Speex Resampler
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexResamplerCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexResamplerCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    channels: jint,
    in_rate: jint,
    out_rate: jint,
    quality: jint,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (Ok(ch), Ok(ir), Ok(or)) = (
            u32::try_from(channels),
            u32::try_from(in_rate),
            u32::try_from(out_rate),
        ) else {
            return 0;
        };
        let Ok(rs) = SpeexResampler::new(ch, ir, or, quality) else {
            return 0;
        };
        RESAMPLERS.insert(rs)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexResamplerProcessInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexResamplerProcessInt<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    channel_index: jint,
    in_pcm: JShortArray<'local>,
    in_len: jint,
    out_pcm: JShortArray<'local>,
    out_len: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (Ok(ch), Ok(in_usize), Ok(out_usize)) = (
            u32::try_from(channel_index),
            usize::try_from(in_len),
            usize::try_from(out_len),
        ) else {
            return RESAMPLER_ERR_INVALID_ARG;
        };
        if in_usize == 0 || out_usize == 0 || in_pcm.is_null() || out_pcm.is_null() {
            return RESAMPLER_ERR_INVALID_ARG;
        }
        with_short_scratch(in_usize, |in_buf| {
            if read_short_prefix(&env, &in_pcm, in_usize, in_buf).is_none() {
                return RESAMPLER_ERR_INVALID_ARG;
            }
            with_short_scratch(out_usize, |out_buf| {
                let Some(rc) = RESAMPLERS.with(handle, |rs| rs.process_int(ch, in_buf, out_buf))
                else {
                    return RESAMPLER_ERR_INVALID_ARG;
                };
                if rc == 0 && write_short_prefix(&env, &out_pcm, out_buf).is_none() {
                    return RESAMPLER_ERR_INVALID_ARG;
                }
                rc
            })
        })
    }))
    .unwrap_or(RESAMPLER_ERR_INVALID_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexResamplerDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexResamplerDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        RESAMPLERS.remove(handle);
    }));
}

// =========================================================================
// Voice TX Pipeline
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeTxPipelineCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeTxPipelineCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    channels: jint,
    frame_size: jint,
    frames_per_packet: jint,
    bitrate: jint,
    enable_rnnoise: jboolean,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return 0;
        };
        let Ok(fpp_usize) = usize::try_from(frames_per_packet) else {
            return 0;
        };
        match VoiceTxPipeline::new(
            sample_rate,
            channels,
            frame_usize,
            fpp_usize,
            bitrate,
            enable_rnnoise != 0,
        ) {
            Ok(pipe) => TX_PIPELINES.insert(pipe),
            Err(_) => 0,
        }
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeTxPipelineEncode`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeTxPipelineEncode<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    pcm: JShortArray<'local>,
    frame_size: jint,
    out_data: JByteArray<'local>,
    max_data_bytes: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return OPUS_BAD_ARG;
        };
        let Ok(max_out_usize) = usize::try_from(max_data_bytes) else {
            return OPUS_BAD_ARG;
        };
        if frame_usize == 0 || max_out_usize == 0 || pcm.is_null() || out_data.is_null() {
            return OPUS_BAD_ARG;
        }
        with_short_scratch(frame_usize, |in_buf| {
            if read_short_prefix(&env, &pcm, frame_usize, in_buf).is_none() {
                return OPUS_BAD_ARG;
            }
            with_byte_scratch(max_out_usize, |pkt_buf| {
                let res = TX_PIPELINES.with(handle, |pipe| pipe.push_and_encode(in_buf, pkt_buf));
                match res {
                    Some(Ok(0)) => 0,
                    Some(Ok(written)) => {
                        if write_byte_region(&env, &out_data, 0, &pkt_buf[..written]).is_none() {
                            return OPUS_BAD_ARG;
                        }
                        jint::try_from(written).unwrap_or(OPUS_BAD_ARG)
                    }
                    Some(Err(err)) => err,
                    None => OPUS_BAD_ARG,
                }
            })
        })
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeTxPipelineFlush`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeTxPipelineFlush<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_data: JByteArray<'local>,
    max_data_bytes: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(max_out_usize) = usize::try_from(max_data_bytes) else {
            return OPUS_BAD_ARG;
        };
        if max_out_usize == 0 || out_data.is_null() {
            return OPUS_BAD_ARG;
        }
        with_byte_scratch(max_out_usize, |pkt_buf| {
            let res = TX_PIPELINES.with(handle, |pipe| pipe.flush_and_encode(pkt_buf));
            match res {
                Some(Ok(0)) => 0,
                Some(Ok(written)) => {
                    if write_byte_region(&env, &out_data, 0, &pkt_buf[..written]).is_none() {
                        return OPUS_BAD_ARG;
                    }
                    jint::try_from(written).unwrap_or(OPUS_BAD_ARG)
                }
                Some(Err(err)) => err,
                None => OPUS_BAD_ARG,
            }
        })
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeTxPipelineCtlGetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeTxPipelineCtlGetInt<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        match TX_PIPELINES.with(handle, |pipe| pipe.ctl_get_int(request)) {
            Some(Ok(val)) => val,
            Some(Err(err)) => err,
            None => OPUS_BAD_ARG,
        }
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeTxPipelineDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeTxPipelineDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        TX_PIPELINES.remove(handle);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeBuildOpusVoicePacket`; nothing else defines it.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeBuildOpusVoicePacket<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    target_id: jint,
    seq: jlong,
    opus: JByteArray<'local>,
    opus_len: jint,
    terminator: jboolean,
    out_packet: JByteArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if out_packet.is_null() {
            return -1;
        }
        let Ok(out_cap) = env
            .get_array_length(&out_packet)
            .map(|n| usize::try_from(n).unwrap_or(0))
        else {
            let _ = env.exception_clear();
            return -1;
        };
        // The target is 5 bits on the wire; the header byte masks it.
        let target = (target_id & 0x1F) as u8;
        let built = with_read_bytes(&env, &opus, 0, opus_len, |payload| {
            with_byte_scratch(out_cap, |buf| {
                let n = build_mumble_opus_udp_packet(target, seq, payload, terminator != 0, buf)?;
                write_byte_region(&env, &out_packet, 0, &buf[..n])?;
                jint::try_from(n).ok()
            })
        })
        .flatten();
        built.unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeParseUdpVoiceHeader`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeParseUdpVoiceHeader<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
    len: jint,
    out_meta: JLongArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if data.is_null() || out_meta.is_null() || len < 3 {
            return 0;
        }
        let header_slice_len = len.min(32);
        let parsed = with_read_bytes(&env, &data, 0, header_slice_len, |bytes| {
            let (session, u1) = parse_mumble_varint(bytes.get(1..)?)?;
            let seq_offset = 1 + u1;
            let (seq, u2) = parse_mumble_varint(bytes.get(seq_offset..)?)?;
            let payload_offset = seq_offset + u2;
            Some([session, seq, i64::try_from(payload_offset).ok()?])
        })
        .flatten();
        let Some(meta) = parsed else {
            return 0;
        };
        let Ok(out_len) = env.get_array_length(&out_meta) else {
            let _ = env.exception_clear();
            return 0;
        };
        if out_len < 3 {
            return 0;
        }
        if env.set_long_array_region(&out_meta, 0, &meta).is_err() {
            let _ = env.exception_clear();
            return 0;
        }
        1
    }))
    .unwrap_or(0)
}
