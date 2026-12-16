//! Fast-path JNI bridge exposing Opus, Speex, and JitterBuffer operations on
//! `se.lublin.humla.audio.NativeAudio` inside the unified `libmumla_native.so`.

use std::mem::MaybeUninit;
use std::sync::{Arc, Condvar, Mutex, OnceLock, RwLock};
use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JFloatArray, JIntArray, JLongArray, JObjectArray, JShortArray};
use jni::sys::{jboolean, jbyte, jfloat, jint, jlong};
use mumla_audio::rx_mixer::RxMixerEngine;
use mumla_audio::{
    JITTER_BUFFER_BAD_ARGUMENT, JITTER_BUFFER_OK, JitterBuffer, OPUS_BAD_ARG, OpusDecoder,
    OpusEncoder, RESAMPLER_ERR_INVALID_ARG, RnnoiseDenoiser, SpeexDecoder, SpeexPreprocessor,
    SpeexResampler, VoiceTxPipeline, mix_float_to_short, packet_get_nb_frames,
    packet_get_samples_per_frame, parse_mumble_varint,
};

const STACK_BYTES_CAP: usize = 4096;
const STACK_SHORTS_CAP: usize = 2880;
const STACK_FLOATS_CAP: usize = 5760;

type Slot<T> = Arc<Mutex<T>>;
type SlotTable<T> = RwLock<Vec<Option<Slot<T>>>>;

struct HandleTable<T> {
    slots: OnceLock<SlotTable<T>>,
}

impl<T> HandleTable<T> {
    const fn new() -> Self {
        Self {
            slots: OnceLock::new(),
        }
    }

    fn table(&self) -> &SlotTable<T> {
        self.slots.get_or_init(|| RwLock::new(Vec::new()))
    }

    fn insert(&self, val: T) -> jlong {
        let entry = Arc::new(Mutex::new(val));
        let Ok(mut guard) = self.table().write() else {
            return 0;
        };
        for (idx, slot) in guard.iter_mut().enumerate() {
            if slot.is_none() {
                *slot = Some(entry);
                return jlong::try_from(idx + 1).unwrap_or(0);
            }
        }
        guard.push(Some(entry));
        jlong::try_from(guard.len()).unwrap_or(0)
    }

    fn with<R>(&self, handle: jlong, f: impl FnOnce(&mut T) -> R) -> Option<R> {
        if handle <= 0 {
            return None;
        }
        let idx = usize::try_from(handle - 1).ok()?;
        let arc = {
            let guard = self.table().read().ok()?;
            guard.get(idx)?.as_ref()?.clone()
        };
        let mut inner = arc.lock().ok()?;
        Some(f(&mut inner))
    }

    fn remove(&self, handle: jlong) {
        if handle <= 0 {
            return;
        }
        let Ok(idx) = usize::try_from(handle - 1) else {
            return;
        };
        if let Ok(mut guard) = self.table().write()
            && let Some(slot) = guard.get_mut(idx)
        {
            *slot = None;
        }
    }
}

static OPUS_ENCODERS: HandleTable<OpusEncoder> = HandleTable::new();
static OPUS_DECODERS: HandleTable<OpusDecoder> = HandleTable::new();
static JITTER_BUFFERS: HandleTable<JitterBuffer> = HandleTable::new();
static PREPROCESSORS: HandleTable<SpeexPreprocessor> = HandleTable::new();
static RESAMPLERS: HandleTable<SpeexResampler> = HandleTable::new();
static SPEEX_DECODERS: HandleTable<SpeexDecoder> = HandleTable::new();
static RNNOISE_DENOISERS: HandleTable<RnnoiseDenoiser> = HandleTable::new();
static TX_PIPELINES: HandleTable<VoiceTxPipeline> = HandleTable::new();

pub(crate) struct RxMixerSlot {
    pub(crate) engine: Mutex<RxMixerEngine>,
    pub(crate) wake_lock: Mutex<bool>,
    pub(crate) wake_cv: Condvar,
}

static AAUDIO_OUTPUTS: HandleTable<crate::aaudio_engine::AaudioOutputEngine> = HandleTable::new();
static AAUDIO_INPUTS: HandleTable<crate::aaudio_engine::AaudioInputEngine> = HandleTable::new();

static RX_MIXERS: OnceLock<RwLock<Vec<Option<Arc<RxMixerSlot>>>>> = OnceLock::new();

fn rx_mixer_table() -> &'static RwLock<Vec<Option<Arc<RxMixerSlot>>>> {
    RX_MIXERS.get_or_init(|| RwLock::new(Vec::new()))
}

fn get_rx_mixer_slot(handle: jlong) -> Option<Arc<RxMixerSlot>> {
    if handle <= 0 {
        return None;
    }
    let idx = usize::try_from(handle - 1).ok()?;
    let guard = rx_mixer_table().read().ok()?;
    guard.get(idx)?.as_ref().cloned()
}

pub(crate) fn push_rx_mixer_packet(
    handle: jlong,
    session: i32,
    flags: u8,
    seq: i32,
    payload: &[u8],
) -> bool {
    let Some(slot) = get_rx_mixer_slot(handle) else {
        return false;
    };
    {
        let Ok(mut engine) = slot.engine.lock() else {
            return false;
        };
        engine.push_packet(session, flags, seq, payload);
    }
    if let Ok(mut pending) = slot.wake_lock.lock() {
        *pending = true;
        slot.wake_cv.notify_all();
    }
    true
}

pub(crate) fn notify_rx_mixer(handle: jlong) {
    if let Some(slot) = get_rx_mixer_slot(handle)
        && let Ok(mut pending) = slot.wake_lock.lock()
    {
        *pending = true;
        slot.wake_cv.notify_all();
    }
}

fn clear_on_exception(env: &JNIEnv) -> Option<()> {
    if !matches!(env.exception_check(), Ok(false)) {
        let _ = env.exception_clear();
        None
    } else {
        Some(())
    }
}

fn read_byte_region(
    env: &JNIEnv,
    arr: &JByteArray,
    offset: jint,
    len: jint,
    dst: *mut u8,
) -> Option<()> {
    if arr.is_null() || offset < 0 || len < 0 || dst.is_null() {
        return None;
    }
    let raw = env.get_raw();
    // SAFETY: `raw` is this thread's live JNIEnv pointer for this call.
    let get_fn = unsafe { (**raw).GetByteArrayRegion }?;
    // SAFETY: `arr` is non-null, `offset`/`len` are non-negative, and `dst` is writable for `len` bytes.
    unsafe { get_fn(raw, arr.as_raw(), offset, len, dst.cast::<jbyte>()) };
    clear_on_exception(env)
}

fn write_byte_region(env: &JNIEnv, arr: &JByteArray, offset: jint, src: &[u8]) -> Option<()> {
    if arr.is_null() || offset < 0 {
        return None;
    }
    let len = jint::try_from(src.len()).ok()?;
    let raw = env.get_raw();
    // SAFETY: `raw` is this thread's live JNIEnv pointer for this call.
    let set_fn = unsafe { (**raw).SetByteArrayRegion }?;
    // SAFETY: `arr` is non-null, `offset >= 0`, and `src` stays valid for `len` bytes during the call.
    unsafe { set_fn(raw, arr.as_raw(), offset, len, src.as_ptr().cast::<jbyte>()) };
    clear_on_exception(env)
}

fn with_read_bytes<R>(
    env: &JNIEnv,
    arr: &JByteArray,
    offset: jint,
    len: jint,
    f: impl FnOnce(&[u8]) -> R,
) -> Option<R> {
    let n = usize::try_from(len).ok()?;
    if offset < 0 || arr.is_null() {
        return None;
    }
    let arr_len = env.get_array_length(arr).ok()?;
    if offset.checked_add(len).is_none_or(|end| end > arr_len) {
        return None;
    }
    if n == 0 {
        return Some(f(&[]));
    }
    let mut stack = [MaybeUninit::<u8>::uninit(); STACK_BYTES_CAP];
    let mut heap = Vec::new();
    let slice: &[u8] = if n <= STACK_BYTES_CAP {
        let ptr = stack.as_mut_ptr().cast::<u8>();
        read_byte_region(env, arr, offset, len, ptr)?;
        // SAFETY: `read_byte_region` initialized `n` bytes starting at `ptr`.
        unsafe { std::slice::from_raw_parts(ptr, n) }
    } else {
        heap.resize(n, 0);
        read_byte_region(env, arr, offset, len, heap.as_mut_ptr())?;
        &heap[..n]
    };
    Some(f(slice))
}

fn with_short_scratch<R>(len: usize, f: impl FnOnce(&mut [i16]) -> R) -> R {
    let mut stack = [0i16; STACK_SHORTS_CAP];
    let mut heap = Vec::new();
    let buf = if len <= STACK_SHORTS_CAP {
        &mut stack[..len]
    } else {
        heap.resize(len, 0);
        &mut heap[..]
    };
    f(buf)
}

fn with_float_scratch<R>(len: usize, f: impl FnOnce(&mut [f32]) -> R) -> R {
    let mut stack = [0.0f32; STACK_FLOATS_CAP];
    let mut heap = Vec::new();
    let buf = if len <= STACK_FLOATS_CAP {
        &mut stack[..len]
    } else {
        heap.resize(len, 0.0);
        &mut heap[..]
    };
    f(buf)
}

fn with_byte_scratch<R>(len: usize, f: impl FnOnce(&mut [u8]) -> R) -> R {
    let mut stack = [0u8; STACK_BYTES_CAP];
    let mut heap = Vec::new();
    let buf = if len <= STACK_BYTES_CAP {
        &mut stack[..len]
    } else {
        heap.resize(len, 0);
        &mut heap[..]
    };
    f(buf)
}

fn write_int_scalar(env: &JNIEnv, arr: &JIntArray, idx: jint, val: jint) {
    if !arr.is_null()
        && idx >= 0
        && env.set_int_array_region(arr, idx, &[val]).is_err()
    {
        let _ = env.exception_clear();
    }
}

fn read_short_prefix(env: &JNIEnv, arr: &JShortArray, count: usize, dst: &mut [i16]) -> Option<()> {
    if arr.is_null() || dst.len() < count {
        return None;
    }
    let arr_len = usize::try_from(env.get_array_length(arr).ok()?).ok()?;
    if arr_len < count {
        return None;
    }
    if env.get_short_array_region(arr, 0, &mut dst[..count]).is_err() {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

fn write_short_prefix(env: &JNIEnv, arr: &JShortArray, src: &[i16]) -> Option<()> {
    if arr.is_null() {
        return None;
    }
    let arr_len = usize::try_from(env.get_array_length(arr).ok()?).ok()?;
    if arr_len < src.len() {
        return None;
    }
    if env.set_short_array_region(arr, 0, src).is_err() {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

fn write_float_prefix(env: &JNIEnv, arr: &JFloatArray, src: &[f32]) -> Option<()> {
    if arr.is_null() {
        return None;
    }
    let arr_len = usize::try_from(env.get_array_length(arr).ok()?).ok()?;
    if arr_len < src.len() {
        return None;
    }
    if env.set_float_array_region(arr, 0, src).is_err() {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

// =========================================================================
// Opus Encoder
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusEncoderCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusEncoderCreate<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    sample_rate: jint,
    channels: jint,
    application: jint,
    out_error: JIntArray<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        match OpusEncoder::new(sample_rate, channels, application) {
            Ok(enc) => {
                let handle = OPUS_ENCODERS.insert(enc);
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

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusEncoderCtlSetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusEncoderCtlSetInt<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
    value: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        OPUS_ENCODERS
            .with(handle, |enc| enc.ctl_set_int(request, value))
            .unwrap_or(OPUS_BAD_ARG)
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusEncoderCtlGetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusEncoderCtlGetInt<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        OPUS_ENCODERS
            .with(handle, |enc| enc.ctl_get_int(request).unwrap_or_else(|e| e))
            .unwrap_or(OPUS_BAD_ARG)
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusEncode`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusEncode<'local>(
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
        let Ok(max_bytes) = usize::try_from(max_data_bytes) else {
            return OPUS_BAD_ARG;
        };
        if frame_usize == 0 || max_bytes == 0 || out_data.is_null() {
            return OPUS_BAD_ARG;
        }
        let Ok(out_arr_len) = env.get_array_length(&out_data) else {
            let _ = env.exception_clear();
            return OPUS_BAD_ARG;
        };
        if out_arr_len < max_data_bytes {
            return OPUS_BAD_ARG;
        }

        with_short_scratch(frame_usize, |pcm_buf| {
            if read_short_prefix(&env, &pcm, frame_usize, pcm_buf).is_none() {
                return OPUS_BAD_ARG;
            }
            with_byte_scratch(max_bytes, |out_buf| {
                let encoded = OPUS_ENCODERS.with(handle, |enc| enc.encode(pcm_buf, frame_usize, out_buf));
                match encoded {
                    Some(Ok(n)) => {
                        if write_byte_region(&env, &out_data, 0, &out_buf[..n]).is_none() {
                            return OPUS_BAD_ARG;
                        }
                        jint::try_from(n).unwrap_or(OPUS_BAD_ARG)
                    }
                    Some(Err(err)) => err,
                    None => OPUS_BAD_ARG,
                }
            })
        })
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusEncoderDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusEncoderDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        OPUS_ENCODERS.remove(handle);
    }));
}

// =========================================================================
// Opus Decoder & Packet Inspection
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
// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusDecodeFloat`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusDecodeFloat<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    offset: jint,
    len: jint,
    out_pcm: JFloatArray<'local>,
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
            with_float_scratch(frame_usize, |out_buf| {
                let decoded =
                    OPUS_DECODERS.with(handle, |dec| dec.decode_float(packet, out_buf, frame_usize, fec));
                match decoded {
                    Some(Ok(samples)) => {
                        if write_float_prefix(&env, &out_pcm, &out_buf[..samples]).is_none() {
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
            with_read_bytes(&env, &data, offset, len, |pkt| decode_with_packet(Some(pkt)))
                .unwrap_or(OPUS_BAD_ARG)
        }
    }))
    .unwrap_or(OPUS_BAD_ARG)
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
                let decoded =
                    OPUS_DECODERS.with(handle, |dec| dec.decode_short(packet, out_buf, frame_usize, fec));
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
            with_read_bytes(&env, &data, offset, len, |pkt| decode_with_packet(Some(pkt)))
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

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusPacketGetNbFrames`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusPacketGetNbFrames<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
    len: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        with_read_bytes(&env, &data, 0, len, packet_get_nb_frames).unwrap_or(OPUS_BAD_ARG)
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeOpusPacketGetSamplesPerFrame`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeOpusPacketGetSamplesPerFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
    sample_rate: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if data.is_null() {
            return OPUS_BAD_ARG;
        }
        let mut first = [0u8; 1];
        if read_byte_region(&env, &data, 0, 1, first.as_mut_ptr()).is_none() {
            return OPUS_BAD_ARG;
        }
        packet_get_samples_per_frame(&first, sample_rate)
    }))
    .unwrap_or(OPUS_BAD_ARG)
}

// =========================================================================
// Speex Jitter Buffer
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    frame_size: jint,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(jb) = JitterBuffer::new(frame_size) else {
            return 0;
        };
        JITTER_BUFFERS.insert(jb)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferCtlSetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferCtlSetInt<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
    value: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS
            .with(handle, |jb| jb.ctl_set_int(request, value))
            .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
    }))
    .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferCtlGetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferCtlGetInt<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS
            .with(handle, |jb| jb.ctl_get_int(request).unwrap_or_else(|e| e))
            .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
    }))
    .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferGetPointerTimestamp`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferGetPointerTimestamp<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS
            .with(handle, JitterBuffer::pointer_timestamp)
            .unwrap_or(0)
    }))
    .unwrap_or(0)
}

#[allow(clippy::too_many_arguments)]
// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferPut`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferPut<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    offset: jint,
    len: jint,
    timestamp: jint,
    span: jint,
    sequence: jint,
    user_data: jint,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let ts_u32 = u32::from_ne_bytes(timestamp.to_ne_bytes());
        let span_u32 = u32::from_ne_bytes(span.to_ne_bytes());
        let seq_u16 = u16::try_from(sequence & 0xFFFF).unwrap_or(0);
        let user_u32 = u32::from_ne_bytes(user_data.to_ne_bytes());
        let _ = with_read_bytes(&env, &data, offset, len, |pkt| {
            JITTER_BUFFERS.with(handle, |jb| jb.put(pkt, ts_u32, span_u32, seq_u16, user_u32));
        });
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferGet`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferGet<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    out_data: JByteArray<'local>,
    max_len: jint,
    frame_size: jint,
    out_meta: JIntArray<'local>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(max_usize) = usize::try_from(max_len) else {
            return JITTER_BUFFER_BAD_ARGUMENT;
        };
        if max_usize == 0 || frame_size <= 0 || out_data.is_null() {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }
        let Ok(out_arr_len) = env.get_array_length(&out_data) else {
            let _ = env.exception_clear();
            return JITTER_BUFFER_BAD_ARGUMENT;
        };
        if out_arr_len < max_len {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }

        with_byte_scratch(max_usize, |out_buf| {
            let Some(outcome) = JITTER_BUFFERS.with(handle, |jb| jb.get(out_buf, frame_size)) else {
                return JITTER_BUFFER_BAD_ARGUMENT;
            };
            if outcome.status == JITTER_BUFFER_OK {
                let copy_len = usize::try_from(outcome.len).unwrap_or(0).min(out_buf.len());
                if write_byte_region(&env, &out_data, 0, &out_buf[..copy_len]).is_none() {
                    return JITTER_BUFFER_BAD_ARGUMENT;
                }
                if !out_meta.is_null() {
                    let meta = [
                        i32::try_from(copy_len).unwrap_or(0),
                        i32::from_ne_bytes(outcome.user_data.to_ne_bytes()),
                    ];
                    if env.set_int_array_region(&out_meta, 0, &meta).is_err() {
                        let _ = env.exception_clear();
                    }
                }
            }
            outcome.status
        })
    }))
    .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferUpdateDelay`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferUpdateDelay<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS
            .with(handle, JitterBuffer::update_delay)
            .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
    }))
    .unwrap_or(JITTER_BUFFER_BAD_ARGUMENT)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferTick`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferTick<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS.with(handle, JitterBuffer::tick);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferReset`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferReset<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS.with(handle, JitterBuffer::reset);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeJitterBufferDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeJitterBufferDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        JITTER_BUFFERS.remove(handle);
    }));
}

// =========================================================================
// Speex Preprocessor
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexPreprocessCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexPreprocessCreate<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    frame_size: jint,
    sample_rate: jint,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(pp) = SpeexPreprocessor::new(frame_size, sample_rate) else {
            return 0;
        };
        PREPROCESSORS.insert(pp)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexPreprocessCtlSetInt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexPreprocessCtlSetInt<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    request: jint,
    value: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        PREPROCESSORS
            .with(handle, |pp| pp.ctl_set_int(request, value))
            .unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexPreprocessRun`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexPreprocessRun<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    pcm: JShortArray<'local>,
    frame_size: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return -1;
        };
        if frame_usize == 0 || pcm.is_null() {
            return -1;
        }
        with_short_scratch(frame_usize, |buf| {
            if read_short_prefix(&env, &pcm, frame_usize, buf).is_none() {
                return -1;
            }
            let Some(rc) = PREPROCESSORS.with(handle, |pp| pp.run(buf)) else {
                return -1;
            };
            if write_short_prefix(&env, &pcm, buf).is_none() {
                return -1;
            }
            rc
        })
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexPreprocessDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexPreprocessDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        PREPROCESSORS.remove(handle);
    }));
}

// =========================================================================
// Speex Resampler
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexResamplerCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexResamplerCreate<
    'local,
>(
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
// Speex UWB Decoder
// =========================================================================

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexDecoderCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexDecoderCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(dec) = SpeexDecoder::new() else {
            return 0;
        };
        SPEEX_DECODERS.insert(dec)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexDecodeFloat`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexDecodeFloat<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    offset: jint,
    len: jint,
    out_pcm: JFloatArray<'local>,
    frame_size: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return -1;
        };
        if frame_usize == 0 || out_pcm.is_null() {
            return -1;
        }
        let decode_with_packet = |packet: Option<&[u8]>| -> jint {
            with_float_scratch(frame_usize, |out_buf| {
                let decoded =
                    SPEEX_DECODERS.with(handle, |dec| dec.decode_float(packet, out_buf, frame_usize));
                match decoded {
                    Some(Ok(samples)) => {
                        if write_float_prefix(&env, &out_pcm, &out_buf[..samples]).is_none() {
                            return -1;
                        }
                        jint::try_from(samples).unwrap_or(-1)
                    }
                    Some(Err(err)) => err,
                    None => -1,
                }
            })
        };

        if data.is_null() {
            decode_with_packet(None)
        } else {
            with_read_bytes(&env, &data, offset, len, |pkt| decode_with_packet(Some(pkt)))
                .unwrap_or(-1)
        }
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexDecodeShort`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexDecodeShort<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    offset: jint,
    len: jint,
    out_pcm: JShortArray<'local>,
    frame_size: jint,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(frame_usize) = usize::try_from(frame_size) else {
            return -1;
        };
        if frame_usize == 0 || out_pcm.is_null() {
            return -1;
        }
        let decode_with_packet = |packet: Option<&[u8]>| -> jint {
            with_short_scratch(frame_usize, |out_buf| {
                let decoded =
                    SPEEX_DECODERS.with(handle, |dec| dec.decode_short(packet, out_buf, frame_usize));
                match decoded {
                    Some(Ok(samples)) => {
                        if write_short_prefix(&env, &out_pcm, &out_buf[..samples]).is_none() {
                            return -1;
                        }
                        jint::try_from(samples).unwrap_or(-1)
                    }
                    Some(Err(err)) => err,
                    None => -1,
                }
            })
        };

        if data.is_null() {
            decode_with_packet(None)
        } else {
            with_read_bytes(&env, &data, offset, len, |pkt| decode_with_packet(Some(pkt)))
                .unwrap_or(-1)
        }
    }))
    .unwrap_or(-1)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeSpeexDecoderDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeSpeexDecoderDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        SPEEX_DECODERS.remove(handle);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRnnoiseCreate`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRnnoiseCreate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        RNNOISE_DENOISERS.insert(RnnoiseDenoiser::new())
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRnnoiseProcess`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRnnoiseProcess<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    pcm: JShortArray<'local>,
    len: jint,
) -> jfloat {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(sample_count) = usize::try_from(len) else {
            return -1.0;
        };
        if sample_count == 0 || pcm.is_null() {
            return -1.0;
        }
        with_short_scratch(sample_count, |buf| {
            if read_short_prefix(&env, &pcm, sample_count, buf).is_none() {
                return -1.0;
            }
            let vad = RNNOISE_DENOISERS
                .with(handle, |denoiser| denoiser.process_in_place(buf))
                .and_then(Result::ok);
            let Some(vad_prob) = vad else {
                return -1.0;
            };
            if write_short_prefix(&env, &pcm, buf).is_none() {
                return -1.0;
            }
            vad_prob
        })
    }))
    .unwrap_or(-1.0)
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRnnoiseDestroy`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRnnoiseDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        RNNOISE_DENOISERS.remove(handle);
    }));
}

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

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeMixFloatToShort`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeMixFloatToShort<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    sources: JObjectArray<'local>,
    source_count: jint,
    out_pcm: JShortArray<'local>,
    out_offset: jint,
    len: jint,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(count) = usize::try_from(source_count) else {
            return;
        };
        let Ok(out_len) = usize::try_from(len) else {
            return;
        };
        if count == 0 || out_len == 0 || sources.is_null() || out_pcm.is_null() || out_offset < 0 {
            return;
        }
        let Ok(arr_count) = env.get_array_length(&sources).map(|n| usize::try_from(n).unwrap_or(0)) else {
            let _ = env.exception_clear();
            return;
        };
        let count = count.min(arr_count);
        if count == 0 {
            return;
        }
        let Ok(pcm_len) = env.get_array_length(&out_pcm) else {
            let _ = env.exception_clear();
            return;
        };
        if out_offset.checked_add(len).is_none_or(|end| end > pcm_len) {
            return;
        }

        let mut source_bufs: Vec<Vec<f32>> = Vec::with_capacity(count);
        for i in 0..count {
            let Ok(idx) = jint::try_from(i) else {
                break;
            };
            let Ok(obj) = env.get_object_array_element(&sources, idx) else {
                let _ = env.exception_clear();
                continue;
            };
            if obj.is_null() {
                continue;
            }
            let float_arr = JFloatArray::from(obj);
            let Ok(flen) = env.get_array_length(&float_arr).map(|n| usize::try_from(n).unwrap_or(0)) else {
                let _ = env.exception_clear();
                continue;
            };
            let copy_len = flen.min(out_len);
            if copy_len == 0 {
                continue;
            }
            let mut buf = vec![0.0f32; copy_len];
            let Ok(copy_jint) = jint::try_from(copy_len) else {
                continue;
            };
            let _ = copy_jint;
            if env.get_float_array_region(&float_arr, 0, &mut buf).is_err() {
                let _ = env.exception_clear();
                continue;
            }
            source_bufs.push(buf);
        }
        if source_bufs.is_empty() {
            return;
        }
        let slices: Vec<&[f32]> = source_bufs.iter().map(Vec::as_slice).collect();
        with_short_scratch(out_len, |out_buf| {
            let mut accum = Vec::new();
            mix_float_to_short(&slices, out_buf, &mut accum);
            if env.set_short_array_region(&out_pcm, out_offset, out_buf).is_err() {
                let _ = env.exception_clear();
            }
        });
    }));
}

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
        let slot = Arc::new(RxMixerSlot {
            engine: Mutex::new(RxMixerEngine::new(req_usize)),
            wake_lock: Mutex::new(false),
            wake_cv: Condvar::new(),
        });
        let Ok(mut guard) = rx_mixer_table().write() else {
            return 0;
        };
        for (idx, entry) in guard.iter_mut().enumerate() {
            if entry.is_none() {
                *entry = Some(slot);
                return jlong::try_from(idx + 1).unwrap_or(0);
            }
        }
        guard.push(Some(slot));
        jlong::try_from(guard.len()).unwrap_or(0)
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
            push_rx_mixer_packet(handle, session, (flags & 0xFF) as u8, seq, bytes);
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
        let Some(slot) = get_rx_mixer_slot(handle) else {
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
            if ok && env.set_short_array_region(&out_pcm, 0, &out_buf[..req_usize]).is_err() {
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
            let max_ints = env.get_array_length(&out_talk_events).ok().and_then(|n| usize::try_from(n).ok()).unwrap_or(0);
            let max_events = (max_ints / 2).min(events.len()).min(16);
            if max_events > 0 {
                let mut flat = [0i32; 32];
                for (i, &(sid, st)) in events.iter().take(max_events).enumerate() {
                    flat[i * 2] = sid;
                    flat[i * 2 + 1] = i32::from(st);
                }
                if env.set_int_array_region(&out_talk_events, 0, &flat[..max_events * 2]).is_err() {
                    let _ = env.exception_clear();
                } else {
                    emitted_events = max_events;
                }
            }
        }

        if has_audio {
            jint::try_from(emitted_events).unwrap_or(0)
        } else if emitted_events > 0 {
            // Return negative (-1 - eventCount) when audio stopped this tick but talk-state PASSIVE events fired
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
        let Some(slot) = get_rx_mixer_slot(handle) else {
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
            match slot.wake_cv.wait_timeout(pending, Duration::from_millis(ms)) {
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
        notify_rx_mixer(handle);
    }));
}

// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeRxMixerClear`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeRxMixerClear<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if let Some(slot) = get_rx_mixer_slot(handle)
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
        notify_rx_mixer(handle);
        if handle <= 0 {
            return;
        }
        if let Ok(idx) = usize::try_from(handle - 1)
            && let Ok(mut guard) = rx_mixer_table().write()
            && let Some(slot) = guard.get_mut(idx)
        {
            *slot = None;
        }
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
        let Some(slot) = get_rx_mixer_slot(rx_handle) else {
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

/// Polls talk events & stats from the AAudio output callback.
/// Return value:
/// - `>= 0`: stream active, count of talk events written to `out_talk_events`
/// - `-1`: stream became idle (`-1 - eventCount` if events also fired)
/// - `i32::MIN`: fatal error / disconnected (caller should reopen or fallback to AudioTrack)
// SAFETY: JNI entry point for `se.lublin.humla.audio.NativeAudio.nativeAaudioOutputPollEvents`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_audio_NativeAudio_nativeAaudioOutputPollEvents<'local>(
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
        if copy_len > 0 && env.set_byte_array_region(&out_packet, 0, &i8_slice).is_err() {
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
