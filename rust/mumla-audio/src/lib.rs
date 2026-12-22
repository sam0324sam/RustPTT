//! Safe RAII Rust bindings over the statically linked vendored Opus and Speex C libraries.

pub mod rx_mixer;
pub mod tx_dsp;

use std::ffi::{c_char, c_float, c_int};
use std::ptr::NonNull;

use tx_dsp::{AdaptiveWindGuard, HighPassFilter80Hz, is_pure_tone_frame, soft_limit};

pub const OPUS_OK: i32 = 0;
pub const OPUS_BAD_ARG: i32 = -1;
pub const OPUS_APPLICATION_VOIP: i32 = 2048;

pub const OPUS_SET_BITRATE_REQUEST: i32 = 4002;
pub const OPUS_GET_BITRATE_REQUEST: i32 = 4003;
pub const OPUS_SET_VBR_REQUEST: i32 = 4006;
pub const OPUS_SET_COMPLEXITY_REQUEST: i32 = 4010;
pub const OPUS_SET_INBAND_FEC_REQUEST: i32 = 4012;
pub const OPUS_SET_PACKET_LOSS_PERC_REQUEST: i32 = 4014;
pub const OPUS_SET_DTX_REQUEST: i32 = 4016;
pub const OPUS_SET_SIGNAL_REQUEST: i32 = 4024;
pub const OPUS_SIGNAL_VOICE: i32 = 3001;

pub const JITTER_BUFFER_OK: i32 = 0;
pub const JITTER_BUFFER_MISSING: i32 = 1;
pub const JITTER_BUFFER_INSERTION: i32 = 2;
pub const JITTER_BUFFER_INTERNAL_ERROR: i32 = -1;
pub const JITTER_BUFFER_BAD_ARGUMENT: i32 = -2;

pub const JITTER_BUFFER_SET_MARGIN: i32 = 0;
pub const JITTER_BUFFER_GET_MARGIN: i32 = 1;
pub const JITTER_BUFFER_GET_AVAILABLE_COUNT: i32 = 3;

pub const SPEEX_PREPROCESS_SET_DENOISE: i32 = 0;
pub const SPEEX_PREPROCESS_SET_AGC: i32 = 2;
pub const SPEEX_PREPROCESS_SET_VAD: i32 = 4;
pub const SPEEX_PREPROCESS_SET_DEREVERB: i32 = 8;
pub const SPEEX_PREPROCESS_SET_PROB_START: i32 = 14;
pub const SPEEX_PREPROCESS_SET_NOISE_SUPPRESS: i32 = 18;
pub const SPEEX_PREPROCESS_SET_AGC_TARGET: i32 = 46;

pub const RESAMPLER_ERR_SUCCESS: i32 = 0;
pub const RESAMPLER_ERR_INVALID_ARG: i32 = 3;

pub const RNNOISE_FRAME_SIZE: usize = nnnoiseless::DenoiseState::FRAME_SIZE;

#[repr(C)]
struct COpusEncoder {
    _private: [u8; 0],
}

#[repr(C)]
struct COpusDecoder {
    _private: [u8; 0],
}

#[repr(C)]
struct CJitterBuffer {
    _private: [u8; 0],
}

#[repr(C)]
struct CSpeexPreprocessState {
    _private: [u8; 0],
}

#[repr(C)]
struct CSpeexResamplerState {
    _private: [u8; 0],
}

#[repr(C)]
struct CMumlaSpeexDecoder {
    _private: [u8; 0],
}

unsafe extern "C" {
    fn opus_encoder_create(
        fs: i32,
        channels: c_int,
        application: c_int,
        error: *mut c_int,
    ) -> *mut COpusEncoder;
    fn opus_encode(
        st: *mut COpusEncoder,
        pcm: *const i16,
        frame_size: c_int,
        data: *mut u8,
        max_data_bytes: i32,
    ) -> i32;
    fn opus_encoder_destroy(st: *mut COpusEncoder);
    fn mumla_opus_encoder_ctl_set_int(st: *mut COpusEncoder, request: c_int, value: i32) -> c_int;
    fn mumla_opus_encoder_ctl_get_int(
        st: *mut COpusEncoder,
        request: c_int,
        out: *mut i32,
    ) -> c_int;

    fn opus_decoder_create(fs: i32, channels: c_int, error: *mut c_int) -> *mut COpusDecoder;
    fn opus_decode(
        st: *mut COpusDecoder,
        data: *const u8,
        len: i32,
        pcm: *mut i16,
        frame_size: c_int,
        decode_fec: c_int,
    ) -> c_int;
    fn opus_decode_float(
        st: *mut COpusDecoder,
        data: *const u8,
        len: i32,
        pcm: *mut c_float,
        frame_size: c_int,
        decode_fec: c_int,
    ) -> c_int;
    fn opus_decoder_destroy(st: *mut COpusDecoder);
    fn opus_packet_get_nb_frames(packet: *const u8, len: i32) -> c_int;
    fn opus_packet_get_samples_per_frame(data: *const u8, fs: i32) -> c_int;

    fn jitter_buffer_init(step_size: c_int) -> *mut CJitterBuffer;
    fn jitter_buffer_reset(jitter: *mut CJitterBuffer);
    fn jitter_buffer_destroy(jitter: *mut CJitterBuffer);
    fn jitter_buffer_get_pointer_timestamp(jitter: *mut CJitterBuffer) -> c_int;
    fn jitter_buffer_tick(jitter: *mut CJitterBuffer);
    fn mumla_jitter_buffer_put(
        jb: *mut CJitterBuffer,
        data: *const c_char,
        len: u32,
        timestamp: u32,
        span: u32,
        seq: u16,
        user_data: u32,
    );
    fn mumla_jitter_buffer_get(
        jb: *mut CJitterBuffer,
        out_data: *mut c_char,
        max_len: u32,
        frame_size: i32,
        out_len: *mut u32,
        out_user_data: *mut u32,
    ) -> c_int;
    fn mumla_jitter_buffer_update_delay(jb: *mut CJitterBuffer) -> c_int;
    fn mumla_jitter_buffer_ctl_set_int(jb: *mut CJitterBuffer, request: c_int, value: i32)
    -> c_int;
    fn mumla_jitter_buffer_ctl_get_int(
        jb: *mut CJitterBuffer,
        request: c_int,
        out: *mut i32,
    ) -> c_int;

    fn speex_preprocess_state_init(
        frame_size: c_int,
        sampling_rate: c_int,
    ) -> *mut CSpeexPreprocessState;
    fn speex_preprocess_state_destroy(st: *mut CSpeexPreprocessState);
    fn speex_preprocess_run(st: *mut CSpeexPreprocessState, x: *mut i16) -> c_int;
    fn mumla_speex_preprocess_ctl_set_int(
        st: *mut CSpeexPreprocessState,
        request: c_int,
        value: i32,
    ) -> c_int;

    fn speex_resampler_init(
        nb_channels: u32,
        in_rate: u32,
        out_rate: u32,
        quality: c_int,
        err: *mut c_int,
    ) -> *mut CSpeexResamplerState;
    fn speex_resampler_destroy(st: *mut CSpeexResamplerState);
    fn mumla_speex_resampler_process_int(
        st: *mut CSpeexResamplerState,
        channel_index: u32,
        input: *const i16,
        in_len: u32,
        output: *mut i16,
        out_len: u32,
    ) -> c_int;

    fn mumla_speex_decoder_create() -> *mut CMumlaSpeexDecoder;
    fn mumla_speex_decoder_decode_float(
        st: *mut CMumlaSpeexDecoder,
        data: *const c_char,
        len: c_int,
        out: *mut c_float,
        frame_size: c_int,
    ) -> c_int;
    fn mumla_speex_decoder_decode_short(
        st: *mut CMumlaSpeexDecoder,
        data: *const c_char,
        len: c_int,
        out: *mut i16,
        frame_size: c_int,
    ) -> c_int;
    fn mumla_speex_decoder_destroy(st: *mut CMumlaSpeexDecoder);
}

pub struct OpusEncoder {
    ptr: NonNull<COpusEncoder>,
    channels: usize,
}

// SAFETY: Each OpusEncoder owns an isolated native state and access is synchronized by callers.
unsafe impl Send for OpusEncoder {}

impl OpusEncoder {
    pub fn new(sample_rate: i32, channels: i32, application: i32) -> Result<Self, i32> {
        let Ok(channels_usize) = usize::try_from(channels) else {
            return Err(OPUS_BAD_ARG);
        };
        if !(1..=2).contains(&channels_usize) {
            return Err(OPUS_BAD_ARG);
        }
        let mut err: c_int = 0;
        // SAFETY: `err` points to initialized stack storage for the duration of the call.
        let raw = unsafe { opus_encoder_create(sample_rate, channels, application, &mut err) };
        if err < 0 {
            if !raw.is_null() {
                // SAFETY: `raw` was returned by `opus_encoder_create`.
                unsafe { opus_encoder_destroy(raw) };
            }
            return Err(err);
        }
        let Some(ptr) = NonNull::new(raw) else {
            return Err(-7);
        };
        Ok(Self {
            ptr,
            channels: channels_usize,
        })
    }

    pub fn ctl_set_int(&mut self, request: i32, value: i32) -> i32 {
        // SAFETY: `self.ptr` is a live `OpusEncoder`.
        unsafe { mumla_opus_encoder_ctl_set_int(self.ptr.as_ptr(), request, value) }
    }

    pub fn ctl_get_int(&mut self, request: i32) -> Result<i32, i32> {
        let mut value: i32 = 0;
        // SAFETY: `self.ptr` is live and `value` is a valid stack pointer.
        let rc = unsafe { mumla_opus_encoder_ctl_get_int(self.ptr.as_ptr(), request, &mut value) };
        if rc < 0 { Err(rc) } else { Ok(value) }
    }

    pub fn encode(&mut self, pcm: &[i16], frame_size: usize, out: &mut [u8]) -> Result<usize, i32> {
        let needed_samples = frame_size.checked_mul(self.channels).ok_or(OPUS_BAD_ARG)?;
        if pcm.len() < needed_samples || out.is_empty() {
            return Err(OPUS_BAD_ARG);
        }
        let frame_c = c_int::try_from(frame_size).map_err(|_| OPUS_BAD_ARG)?;
        let out_c = i32::try_from(out.len()).map_err(|_| OPUS_BAD_ARG)?;
        // SAFETY: `pcm` has at least `frame_size * channels` elements and `out` has `out.len()` bytes.
        let n = unsafe {
            opus_encode(
                self.ptr.as_ptr(),
                pcm.as_ptr(),
                frame_c,
                out.as_mut_ptr(),
                out_c,
            )
        };
        if n < 0 {
            Err(n)
        } else {
            usize::try_from(n).map_err(|_| OPUS_BAD_ARG)
        }
    }
}

impl Drop for OpusEncoder {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was allocated by `opus_encoder_create` and has not been freed yet.
        unsafe { opus_encoder_destroy(self.ptr.as_ptr()) };
    }
}

pub struct OpusDecoder {
    ptr: NonNull<COpusDecoder>,
    channels: usize,
}

// SAFETY: Each OpusDecoder owns an isolated native state and access is synchronized by callers.
unsafe impl Send for OpusDecoder {}

impl OpusDecoder {
    pub fn new(sample_rate: i32, channels: i32) -> Result<Self, i32> {
        let Ok(channels_usize) = usize::try_from(channels) else {
            return Err(OPUS_BAD_ARG);
        };
        if !(1..=2).contains(&channels_usize) {
            return Err(OPUS_BAD_ARG);
        }
        let mut err: c_int = 0;
        // SAFETY: `err` points to valid stack storage.
        let raw = unsafe { opus_decoder_create(sample_rate, channels, &mut err) };
        if err < 0 {
            if !raw.is_null() {
                // SAFETY: `raw` was returned by `opus_decoder_create`.
                unsafe { opus_decoder_destroy(raw) };
            }
            return Err(err);
        }
        let Some(ptr) = NonNull::new(raw) else {
            return Err(-7);
        };
        Ok(Self {
            ptr,
            channels: channels_usize,
        })
    }

    pub fn decode_float(
        &mut self,
        packet: Option<&[u8]>,
        out: &mut [f32],
        frame_size: usize,
        decode_fec: bool,
    ) -> Result<usize, i32> {
        let needed_samples = frame_size.checked_mul(self.channels).ok_or(OPUS_BAD_ARG)?;
        if out.len() < needed_samples {
            return Err(OPUS_BAD_ARG);
        }
        let frame_c = c_int::try_from(frame_size).map_err(|_| OPUS_BAD_ARG)?;
        let (data_ptr, data_len) = match packet {
            Some(buf) => {
                let len = i32::try_from(buf.len()).map_err(|_| OPUS_BAD_ARG)?;
                (buf.as_ptr(), len)
            }
            None => (std::ptr::null(), 0),
        };
        // SAFETY: `data_ptr` is either null (PLC) or valid for `data_len` bytes, and `out` fits `frame_size * channels`.
        let n = unsafe {
            opus_decode_float(
                self.ptr.as_ptr(),
                data_ptr,
                data_len,
                out.as_mut_ptr(),
                frame_c,
                c_int::from(decode_fec),
            )
        };
        if n < 0 {
            Err(n)
        } else {
            usize::try_from(n).map_err(|_| OPUS_BAD_ARG)
        }
    }

    pub fn decode_short(
        &mut self,
        packet: Option<&[u8]>,
        out: &mut [i16],
        frame_size: usize,
        decode_fec: bool,
    ) -> Result<usize, i32> {
        let needed_samples = frame_size.checked_mul(self.channels).ok_or(OPUS_BAD_ARG)?;
        if out.len() < needed_samples {
            return Err(OPUS_BAD_ARG);
        }
        let frame_c = c_int::try_from(frame_size).map_err(|_| OPUS_BAD_ARG)?;
        let (data_ptr, data_len) = match packet {
            Some(buf) => {
                let len = i32::try_from(buf.len()).map_err(|_| OPUS_BAD_ARG)?;
                (buf.as_ptr(), len)
            }
            None => (std::ptr::null(), 0),
        };
        // SAFETY: `data_ptr` is either null (PLC) or valid for `data_len` bytes, and `out` fits `frame_size * channels`.
        let n = unsafe {
            opus_decode(
                self.ptr.as_ptr(),
                data_ptr,
                data_len,
                out.as_mut_ptr(),
                frame_c,
                c_int::from(decode_fec),
            )
        };
        if n < 0 {
            Err(n)
        } else {
            usize::try_from(n).map_err(|_| OPUS_BAD_ARG)
        }
    }
}

impl Drop for OpusDecoder {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was allocated by `opus_decoder_create`.
        unsafe { opus_decoder_destroy(self.ptr.as_ptr()) };
    }
}

pub fn packet_get_nb_frames(packet: &[u8]) -> i32 {
    let Ok(len) = i32::try_from(packet.len()) else {
        return OPUS_BAD_ARG;
    };
    if len <= 0 {
        return OPUS_BAD_ARG;
    }
    // SAFETY: `packet` is non-empty and readable for `len` bytes.
    unsafe { opus_packet_get_nb_frames(packet.as_ptr(), len) }
}

pub fn packet_get_samples_per_frame(packet: &[u8], sample_rate: i32) -> i32 {
    if packet.is_empty() || sample_rate <= 0 {
        return OPUS_BAD_ARG;
    }
    // SAFETY: `opus_packet_get_samples_per_frame` reads only `packet[0]`.
    unsafe { opus_packet_get_samples_per_frame(packet.as_ptr(), sample_rate) }
}

pub struct JitterBuffer {
    ptr: NonNull<CJitterBuffer>,
}

// SAFETY: Each JitterBuffer owns an isolated native state and access is synchronized by callers.
unsafe impl Send for JitterBuffer {}

pub struct JitterPacketOutcome {
    pub status: i32,
    pub len: u32,
    pub user_data: u32,
}

impl JitterBuffer {
    pub fn new(step_size: i32) -> Option<Self> {
        if step_size <= 0 {
            return None;
        }
        // SAFETY: `step_size > 0`.
        let ptr = NonNull::new(unsafe { jitter_buffer_init(step_size) })?;
        Some(Self { ptr })
    }

    pub fn ctl_set_int(&mut self, request: i32, value: i32) -> i32 {
        // SAFETY: `self.ptr` is a live `JitterBuffer`.
        unsafe { mumla_jitter_buffer_ctl_set_int(self.ptr.as_ptr(), request, value) }
    }

    pub fn ctl_get_int(&mut self, request: i32) -> Result<i32, i32> {
        let mut out: i32 = 0;
        // SAFETY: `self.ptr` is live and `out` is valid stack storage.
        let rc = unsafe { mumla_jitter_buffer_ctl_get_int(self.ptr.as_ptr(), request, &mut out) };
        if rc < 0 { Err(rc) } else { Ok(out) }
    }

    pub fn pointer_timestamp(&mut self) -> i32 {
        // SAFETY: `self.ptr` is a live `JitterBuffer`.
        unsafe { jitter_buffer_get_pointer_timestamp(self.ptr.as_ptr()) }
    }

    pub fn put(&mut self, data: &[u8], timestamp: u32, span: u32, seq: u16, user_data: u32) {
        let Ok(len) = u32::try_from(data.len()) else {
            return;
        };
        if len == 0 {
            return;
        }
        // SAFETY: `data` is readable for `len` bytes; Speex copies the buffer inside `jitter_buffer_put`.
        unsafe {
            mumla_jitter_buffer_put(
                self.ptr.as_ptr(),
                data.as_ptr().cast::<c_char>(),
                len,
                timestamp,
                span,
                seq,
                user_data,
            );
        }
    }

    pub fn get(&mut self, out_data: &mut [u8], frame_size: i32) -> JitterPacketOutcome {
        let Ok(max_len) = u32::try_from(out_data.len()) else {
            return JitterPacketOutcome {
                status: JITTER_BUFFER_BAD_ARGUMENT,
                len: 0,
                user_data: 0,
            };
        };
        if max_len == 0 || frame_size <= 0 {
            return JitterPacketOutcome {
                status: JITTER_BUFFER_BAD_ARGUMENT,
                len: 0,
                user_data: 0,
            };
        }
        let mut out_len: u32 = 0;
        let mut user_data: u32 = 0;
        // SAFETY: `out_data` is writable for `max_len` bytes, and `out_len`/`user_data` are valid.
        let status = unsafe {
            mumla_jitter_buffer_get(
                self.ptr.as_ptr(),
                out_data.as_mut_ptr().cast::<c_char>(),
                max_len,
                frame_size,
                &mut out_len,
                &mut user_data,
            )
        };
        JitterPacketOutcome {
            status,
            len: out_len.min(max_len),
            user_data,
        }
    }

    pub fn update_delay(&mut self) -> i32 {
        // SAFETY: `self.ptr` is a live `JitterBuffer`.
        unsafe { mumla_jitter_buffer_update_delay(self.ptr.as_ptr()) }
    }

    pub fn tick(&mut self) {
        // SAFETY: `self.ptr` is a live `JitterBuffer`.
        unsafe { jitter_buffer_tick(self.ptr.as_ptr()) };
    }

    pub fn reset(&mut self) {
        // SAFETY: `self.ptr` is a live `JitterBuffer`.
        unsafe { jitter_buffer_reset(self.ptr.as_ptr()) };
    }
}

impl Drop for JitterBuffer {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was created by `jitter_buffer_init`.
        unsafe { jitter_buffer_destroy(self.ptr.as_ptr()) };
    }
}

pub struct SpeexPreprocessor {
    ptr: NonNull<CSpeexPreprocessState>,
    frame_size: usize,
}

// SAFETY: Each SpeexPreprocessor owns an isolated native state.
unsafe impl Send for SpeexPreprocessor {}

impl SpeexPreprocessor {
    pub fn new(frame_size: i32, sample_rate: i32) -> Option<Self> {
        let frame_usize = usize::try_from(frame_size).ok()?;
        if frame_usize == 0 || sample_rate <= 0 {
            return None;
        }
        // SAFETY: `frame_size > 0` and `sample_rate > 0`.
        let ptr = NonNull::new(unsafe { speex_preprocess_state_init(frame_size, sample_rate) })?;
        Some(Self {
            ptr,
            frame_size: frame_usize,
        })
    }

    pub fn ctl_set_int(&mut self, request: i32, value: i32) -> i32 {
        // SAFETY: `self.ptr` is a live `SpeexPreprocessState`.
        unsafe { mumla_speex_preprocess_ctl_set_int(self.ptr.as_ptr(), request, value) }
    }

    pub fn run(&mut self, pcm: &mut [i16]) -> i32 {
        if pcm.len() < self.frame_size {
            return -1;
        }
        // SAFETY: `pcm` has at least `self.frame_size` elements matching state init.
        unsafe { speex_preprocess_run(self.ptr.as_ptr(), pcm.as_mut_ptr()) }
    }
}

impl Drop for SpeexPreprocessor {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was created by `speex_preprocess_state_init`.
        unsafe { speex_preprocess_state_destroy(self.ptr.as_ptr()) };
    }
}

pub struct SpeexResampler {
    ptr: NonNull<CSpeexResamplerState>,
}

// SAFETY: Each SpeexResampler owns an isolated native state.
unsafe impl Send for SpeexResampler {}

impl SpeexResampler {
    pub fn new(channels: u32, in_rate: u32, out_rate: u32, quality: i32) -> Result<Self, i32> {
        if channels == 0 || in_rate == 0 || out_rate == 0 {
            return Err(RESAMPLER_ERR_INVALID_ARG);
        }
        let mut err: c_int = 0;
        // SAFETY: `err` is valid stack storage.
        let raw = unsafe { speex_resampler_init(channels, in_rate, out_rate, quality, &mut err) };
        if err != RESAMPLER_ERR_SUCCESS {
            if !raw.is_null() {
                // SAFETY: `raw` was returned by `speex_resampler_init`.
                unsafe { speex_resampler_destroy(raw) };
            }
            return Err(err);
        }
        let Some(ptr) = NonNull::new(raw) else {
            return Err(1);
        };
        Ok(Self { ptr })
    }

    pub fn process_int(&mut self, channel_index: u32, input: &[i16], output: &mut [i16]) -> i32 {
        let Ok(in_len) = u32::try_from(input.len()) else {
            return RESAMPLER_ERR_INVALID_ARG;
        };
        let Ok(out_len) = u32::try_from(output.len()) else {
            return RESAMPLER_ERR_INVALID_ARG;
        };
        if in_len == 0 || out_len == 0 {
            return RESAMPLER_ERR_INVALID_ARG;
        }
        // SAFETY: `input` and `output` are non-overlapping slices valid for `in_len` / `out_len` shorts.
        unsafe {
            mumla_speex_resampler_process_int(
                self.ptr.as_ptr(),
                channel_index,
                input.as_ptr(),
                in_len,
                output.as_mut_ptr(),
                out_len,
            )
        }
    }
}

impl Drop for SpeexResampler {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was created by `speex_resampler_init`.
        unsafe { speex_resampler_destroy(self.ptr.as_ptr()) };
    }
}

pub struct SpeexDecoder {
    ptr: NonNull<CMumlaSpeexDecoder>,
}

// SAFETY: Each SpeexDecoder owns an isolated native state.
unsafe impl Send for SpeexDecoder {}

impl SpeexDecoder {
    pub fn new() -> Option<Self> {
        // SAFETY: Allocates and initializes a standalone Speex UWB decoder + SpeexBits.
        let ptr = NonNull::new(unsafe { mumla_speex_decoder_create() })?;
        Some(Self { ptr })
    }

    pub fn decode_float(
        &mut self,
        packet: Option<&[u8]>,
        out: &mut [f32],
        frame_size: usize,
    ) -> Result<usize, i32> {
        if frame_size == 0 || out.len() < frame_size {
            return Err(-1);
        }
        let frame_c = c_int::try_from(frame_size).map_err(|_| -1)?;
        let (ptr, len) = match packet {
            Some(buf) => {
                let n = c_int::try_from(buf.len()).map_err(|_| -1)?;
                (buf.as_ptr().cast::<c_char>(), n)
            }
            None => (std::ptr::null(), 0),
        };
        // SAFETY: `ptr` is null or valid for `len` bytes, and `out` has `frame_size` elements.
        let n = unsafe {
            mumla_speex_decoder_decode_float(self.ptr.as_ptr(), ptr, len, out.as_mut_ptr(), frame_c)
        };
        if n < 0 {
            Err(n)
        } else {
            usize::try_from(n).map_err(|_| -1)
        }
    }

    pub fn decode_short(
        &mut self,
        packet: Option<&[u8]>,
        out: &mut [i16],
        frame_size: usize,
    ) -> Result<usize, i32> {
        if frame_size == 0 || out.len() < frame_size {
            return Err(-1);
        }
        let frame_c = c_int::try_from(frame_size).map_err(|_| -1)?;
        let (ptr, len) = match packet {
            Some(buf) => {
                let n = c_int::try_from(buf.len()).map_err(|_| -1)?;
                (buf.as_ptr().cast::<c_char>(), n)
            }
            None => (std::ptr::null(), 0),
        };
        // SAFETY: `ptr` is null or valid for `len` bytes, and `out` has `frame_size` elements.
        let n = unsafe {
            mumla_speex_decoder_decode_short(self.ptr.as_ptr(), ptr, len, out.as_mut_ptr(), frame_c)
        };
        if n < 0 {
            Err(n)
        } else {
            usize::try_from(n).map_err(|_| -1)
        }
    }
}

impl Drop for SpeexDecoder {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was created by `mumla_speex_decoder_create`.
        unsafe { mumla_speex_decoder_destroy(self.ptr.as_ptr()) };
    }
}

/// Real-time 48 kHz AI speech noise suppressor backed by pure-Rust RNNoise (`nnnoiseless`).
pub struct RnnoiseDenoiser {
    state: Box<nnnoiseless::DenoiseState<'static>>,
    in_buf: [f32; RNNOISE_FRAME_SIZE],
    out_buf: [f32; RNNOISE_FRAME_SIZE],
}

impl Default for RnnoiseDenoiser {
    fn default() -> Self {
        Self::new()
    }
}

impl RnnoiseDenoiser {
    pub fn new() -> Self {
        Self {
            state: nnnoiseless::DenoiseState::new(),
            in_buf: [0.0; RNNOISE_FRAME_SIZE],
            out_buf: [0.0; RNNOISE_FRAME_SIZE],
        }
    }

    /// Processes `pcm` in-place in 480-sample (10 ms @ 48 kHz) frames and returns the last frame's VAD probability.
    pub fn process_in_place(&mut self, pcm: &mut [i16]) -> Result<f32, i32> {
        if pcm.is_empty() || !pcm.len().is_multiple_of(RNNOISE_FRAME_SIZE) {
            return Err(OPUS_BAD_ARG);
        }
        let mut last_vad = 0.0f32;
        let (chunks, _) = pcm.as_chunks_mut::<RNNOISE_FRAME_SIZE>();
        for chunk in chunks {
            for (dst, &src) in self.in_buf.iter_mut().zip(chunk.iter()) {
                *dst = f32::from(src);
            }
            last_vad = self.state.process_frame(&mut self.out_buf, &self.in_buf);
            for (dst, &src) in chunk.iter_mut().zip(self.out_buf.iter()) {
                let clamped = src.clamp(f32::from(i16::MIN), f32::from(i16::MAX));
                *dst = clamped.round() as i16;
            }
        }
        Ok(last_vad)
    }
}

/// Decodes a Mumble varint from `data`, returning `(value, bytes_consumed)`.
/// Matches `se.lublin.humla.net.PacketBuffer.readLong()` bit-for-bit.
pub fn parse_mumble_varint(data: &[u8]) -> Option<(i64, usize)> {
    parse_mumble_varint_inner(data, false)
}

fn parse_mumble_varint_inner(data: &[u8], in_invert: bool) -> Option<(i64, usize)> {
    let v = *data.first()?;
    if (v & 0x80) == 0x00 {
        return Some((i64::from(v & 0x7F), 1));
    }
    if (v & 0xC0) == 0x80 {
        let b1 = *data.get(1)?;
        return Some(((i64::from(v & 0x3F) << 8) | i64::from(b1), 2));
    }
    if (v & 0xF0) == 0xF0 {
        let tmp = v & 0xFC;
        return match tmp {
            0xF0 => {
                let bytes = data.get(1..5)?;
                let val = (i64::from(bytes[0]) << 24)
                    | (i64::from(bytes[1]) << 16)
                    | (i64::from(bytes[2]) << 8)
                    | i64::from(bytes[3]);
                Some((val, 5))
            }
            0xF4 => {
                let bytes = data.get(1..9)?;
                let val = (i64::from(bytes[0]) << 56)
                    | (i64::from(bytes[1]) << 48)
                    | (i64::from(bytes[2]) << 40)
                    | (i64::from(bytes[3]) << 32)
                    | (i64::from(bytes[4]) << 24)
                    | (i64::from(bytes[5]) << 16)
                    | (i64::from(bytes[6]) << 8)
                    | i64::from(bytes[7]);
                Some((val, 9))
            }
            0xF8 => {
                if in_invert {
                    return None;
                }
                let (inner, used) = parse_mumble_varint_inner(data.get(1..)?, true)?;
                Some((!inner, 1 + used))
            }
            0xFC => Some((!(i64::from(v & 0x03)), 1)),
            _ => None,
        };
    }
    if (v & 0xF0) == 0xE0 {
        let bytes = data.get(1..4)?;
        let val = (i64::from(v & 0x0F) << 24)
            | (i64::from(bytes[0]) << 16)
            | (i64::from(bytes[1]) << 8)
            | i64::from(bytes[2]);
        return Some((val, 4));
    }
    if (v & 0xE0) == 0xC0 {
        let bytes = data.get(1..3)?;
        let val = (i64::from(v & 0x1F) << 16) | (i64::from(bytes[0]) << 8) | i64::from(bytes[1]);
        return Some((val, 3));
    }
    None
}

/// Mixes normalized `[-1.0, 1.0]` float speaker streams into clipped 16-bit PCM output.
pub fn mix_float_to_short(sources: &[&[f32]], out: &mut [i16], accum: &mut Vec<f32>) {
    let len = out.len();
    if len == 0 || sources.is_empty() {
        out.fill(0);
        return;
    }
    if sources.len() == 1 {
        let src = sources[0];
        let limit = len.min(src.len());
        for (dst, &sample) in out[..limit].iter_mut().zip(src[..limit].iter()) {
            let clamped = sample.clamp(-1.0, 1.0);
            *dst = (clamped * f32::from(i16::MAX)) as i16;
        }
        if limit < len {
            out[limit..].fill(0);
        }
        return;
    }

    if accum.len() < len {
        accum.resize(len, 0.0);
    } else {
        accum[..len].fill(0.0);
    }
    for src in sources {
        let limit = len.min(src.len());
        for (acc, &sample) in accum[..limit].iter_mut().zip(src[..limit].iter()) {
            *acc += sample;
        }
    }
    for (dst, &sample) in out.iter_mut().zip(accum[..len].iter()) {
        let clamped = sample.clamp(-1.0, 1.0);
        *dst = (clamped * f32::from(i16::MAX)) as i16;
    }
}

/// Unified native TX voice pipeline: minimal protective frontend + frame accumulation + Opus encoding.
/// Eliminates double JNI array round-trips per 10 ms capture frame.
///
/// Single-responsibility chain (each DSP runs exactly once end-to-end; neural denoising and
/// loudness normalisation are owned by RustPTT-Server's DeepFilterNet3-LL stage):
/// `80 Hz HPF -> AdaptiveWindGuard -> transparent -1 dBFS soft peak limiter -> Opus VBR + FEC`.
pub struct VoiceTxPipeline {
    encoder: OpusEncoder,
    hpf: Option<HighPassFilter80Hz>,
    wind_guard: Option<AdaptiveWindGuard>,
    limiter_enabled: bool,
    frame_size: usize,
    frames_per_packet: usize,
    accum: Vec<i16>,
    buffered_frames: usize,
}

impl VoiceTxPipeline {
    /// `enable_frontend` turns on the HPF / wind guard / peak limiter frontend (only effective for
    /// 48 kHz mono 10 ms frames). The JNI argument is still named `enableRnnoise` for ABI stability.
    pub fn new(
        sample_rate: i32,
        channels: i32,
        frame_size: usize,
        frames_per_packet: usize,
        bitrate: i32,
        enable_frontend: bool,
    ) -> Result<Self, i32> {
        if frame_size == 0 || frames_per_packet == 0 {
            return Err(OPUS_BAD_ARG);
        }
        let channels_usize = usize::try_from(channels).map_err(|_| OPUS_BAD_ARG)?;
        let packet_samples = frame_size
            .checked_mul(frames_per_packet)
            .and_then(|s| s.checked_mul(channels_usize))
            .ok_or(OPUS_BAD_ARG)?;

        let mut encoder = OpusEncoder::new(sample_rate, channels, OPUS_APPLICATION_VOIP)?;
        // VBR gives clearly better speech quality than CBR at the same average bitrate and hands
        // the server-side DeepFilterNet3 a cleaner input.
        let _ = encoder.ctl_set_int(OPUS_SET_VBR_REQUEST, 1);
        let _ = encoder.ctl_set_int(OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_VOICE);
        let _ = encoder.ctl_set_int(OPUS_SET_BITRATE_REQUEST, bitrate);
        let _ = encoder.ctl_set_int(OPUS_SET_COMPLEXITY_REQUEST, 6);
        let _ = encoder.ctl_set_int(OPUS_SET_INBAND_FEC_REQUEST, 1);
        let _ = encoder.ctl_set_int(OPUS_SET_PACKET_LOSS_PERC_REQUEST, 5);
        // Keep DTX disabled during active PTT hold so strong wind never triggers Opus frame drops.
        let _ = encoder.ctl_set_int(OPUS_SET_DTX_REQUEST, 0);

        let use_tx_frontend = enable_frontend
            && sample_rate == 48_000
            && channels == 1
            && frame_size == RNNOISE_FRAME_SIZE;
        let hpf = use_tx_frontend.then(|| HighPassFilter80Hz::new(sample_rate as f32));
        let wind_guard = use_tx_frontend.then(|| AdaptiveWindGuard::new(sample_rate as f32));

        Ok(Self {
            encoder,
            hpf,
            wind_guard,
            limiter_enabled: use_tx_frontend,
            frame_size,
            frames_per_packet,
            accum: vec![0i16; packet_samples],
            buffered_frames: 0,
        })
    }

    pub fn ctl_set_int(&mut self, request: i32, value: i32) -> i32 {
        self.encoder.ctl_set_int(request, value)
    }

    pub fn ctl_get_int(&mut self, request: i32) -> Result<i32, i32> {
        self.encoder.ctl_get_int(request)
    }

    pub fn buffered_frames(&self) -> usize {
        self.buffered_frames
    }

    /// Pushes one capture frame (`frame_size` samples). Returns `Ok(encoded_bytes)` when a packet is ready,
    /// or `Ok(0)` while still accumulating frames.
    pub fn push_and_encode(&mut self, input: &[i16], out_packet: &mut [u8]) -> Result<usize, i32> {
        if input.len() < self.frame_size || self.buffered_frames >= self.frames_per_packet {
            return Err(OPUS_BAD_ARG);
        }
        let dst_offset = self.buffered_frames * self.frame_size;
        let dst = &mut self.accum[dst_offset..dst_offset + self.frame_size];
        dst.copy_from_slice(&input[..self.frame_size]);

        if let Some(ref mut hpf) = self.hpf {
            hpf.process_in_place(dst);
        }
        // DMR permit / roger beeps bypass the wind guard so their crest factor stays intact.
        if let Some(ref mut wg) = self.wind_guard
            && !is_pure_tone_frame(dst)
        {
            wg.process_in_place(dst);
        }
        if self.limiter_enabled {
            tx_dsp::soft_limit_i16_in_place(dst);
        }

        self.buffered_frames += 1;
        if self.buffered_frames < self.frames_per_packet {
            return Ok(0);
        }

        let total_samples = self.frame_size * self.frames_per_packet;
        self.buffered_frames = 0;
        self.encoder
            .encode(&self.accum[..total_samples], total_samples, out_packet)
    }

    /// Zero-pads any buffered frames and encodes immediately; returns `Ok(0)` if buffer is empty.
    pub fn flush_and_encode(&mut self, out_packet: &mut [u8]) -> Result<usize, i32> {
        if self.buffered_frames == 0 {
            return Ok(0);
        }
        let filled = self.buffered_frames * self.frame_size;
        let total_samples = self.frame_size * self.frames_per_packet;
        self.accum[filled..total_samples].fill(0);
        self.buffered_frames = 0;
        self.encoder
            .encode(&self.accum[..total_samples], total_samples, out_packet)
    }

    /// Processes one capture frame and builds a complete Mumble `UDPVoiceOpus` plaintext packet
    /// in `out_udp_packet`. Returns `Ok(udp_len)` when a packet is ready, or `Ok(0)` while accumulating.
    pub fn encode_mumble_udp_packet(
        &mut self,
        input: &[i16],
        amplitude_boost: f32,
        target_id: u8,
        frame_counter: &mut i64,
        out_udp_packet: &mut [u8],
    ) -> Result<usize, i32> {
        if input.len() < self.frame_size {
            return Err(OPUS_BAD_ARG);
        }
        let mut opus_buf = [0u8; 960];
        let enc_len = if (amplitude_boost - 1.0).abs() > 0.01 {
            let mut boosted = [0i16; RNNOISE_FRAME_SIZE];
            let n = self.frame_size.min(boosted.len());
            for (dst, &src) in boosted[..n].iter_mut().zip(input[..n].iter()) {
                // Soft-limit the boosted signal instead of hard-clipping it at full scale.
                let boosted_norm = soft_limit(f32::from(src) * amplitude_boost / 32_768.0);
                *dst = (boosted_norm * 32_768.0)
                    .clamp(f32::from(i16::MIN), f32::from(i16::MAX))
                    .round() as i16;
            }
            self.push_and_encode(&boosted[..n], &mut opus_buf)?
        } else {
            self.push_and_encode(input, &mut opus_buf)?
        };
        *frame_counter += 1;
        if enc_len == 0 {
            return Ok(0);
        }
        let seq = (*frame_counter - i64::try_from(self.frames_per_packet).unwrap_or(1)).max(0);
        build_mumble_opus_udp_packet(target_id, seq, &opus_buf[..enc_len], false, out_udp_packet)
            .ok_or(OPUS_BAD_ARG)
    }

    /// Flushes remaining buffered frames into a terminator Mumble `UDPVoiceOpus` packet.
    pub fn flush_mumble_udp_packet(
        &mut self,
        target_id: u8,
        frame_counter: &mut i64,
        out_udp_packet: &mut [u8],
    ) -> Result<usize, i32> {
        let before = self.buffered_frames;
        if before == 0 {
            let seq = (*frame_counter).max(0);
            *frame_counter = frame_counter.saturating_add(1);
            return build_mumble_opus_udp_packet(target_id, seq, &[], true, out_udp_packet)
                .ok_or(OPUS_BAD_ARG);
        }
        let mut opus_buf = [0u8; 960];
        let enc_len = self.flush_and_encode(&mut opus_buf)?;
        let padded = i64::try_from(self.frames_per_packet.saturating_sub(before)).unwrap_or(0);
        *frame_counter += padded;
        if enc_len == 0 {
            return Ok(0);
        }
        let seq = (*frame_counter - i64::try_from(self.frames_per_packet).unwrap_or(1)).max(0);
        build_mumble_opus_udp_packet(target_id, seq, &opus_buf[..enc_len], true, out_udp_packet)
            .ok_or(OPUS_BAD_ARG)
    }
}

/// Encodes a non-negative Mumble varint into `out`, returning bytes written.
pub fn write_mumble_varint(val: u64, out: &mut [u8]) -> Option<usize> {
    if val < 0x80 {
        *out.first_mut()? = val as u8;
        Some(1)
    } else if val < 0x4000 {
        let s = out.get_mut(..2)?;
        s[0] = ((val >> 8) as u8 & 0x3F) | 0x80;
        s[1] = (val & 0xFF) as u8;
        Some(2)
    } else if val < 0x20_0000 {
        let s = out.get_mut(..3)?;
        s[0] = ((val >> 16) as u8 & 0x1F) | 0xC0;
        s[1] = ((val >> 8) & 0xFF) as u8;
        s[2] = (val & 0xFF) as u8;
        Some(3)
    } else if val < 0x1000_0000 {
        let s = out.get_mut(..4)?;
        s[0] = ((val >> 24) as u8 & 0x0F) | 0xE0;
        s[1] = ((val >> 16) & 0xFF) as u8;
        s[2] = ((val >> 8) & 0xFF) as u8;
        s[3] = (val & 0xFF) as u8;
        Some(4)
    } else {
        let s = out.get_mut(..5)?;
        s[0] = 0xF0;
        s[1] = ((val >> 24) & 0xFF) as u8;
        s[2] = ((val >> 16) & 0xFF) as u8;
        s[3] = ((val >> 8) & 0xFF) as u8;
        s[4] = (val & 0xFF) as u8;
        Some(5)
    }
}

pub fn build_mumble_opus_udp_packet(
    target_id: u8,
    seq: i64,
    opus_payload: &[u8],
    terminator: bool,
    out: &mut [u8],
) -> Option<usize> {
    if out.is_empty() || opus_payload.len() >= (1 << 13) {
        return None;
    }
    out[0] = (4u8 << 5) | (target_id & 0x1F);
    let mut pos = 1usize;
    pos += write_mumble_varint(u64::try_from(seq.max(0)).ok()?, out.get_mut(pos..)?)?;
    let mut header = u64::try_from(opus_payload.len()).ok()?;
    if terminator {
        header |= 1 << 13;
    }
    pos += write_mumble_varint(header, out.get_mut(pos..)?)?;
    let dst = out.get_mut(pos..pos + opus_payload.len())?;
    dst.copy_from_slice(opus_payload);
    Some(pos + opus_payload.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synth_sine(len: usize, sample_rate: f32, freq: f32, amp: f32) -> Vec<i16> {
        (0..len)
            .map(|i| {
                let theta = 2.0 * std::f32::consts::PI * freq * (i as f32) / sample_rate;
                (theta.sin() * amp) as i16
            })
            .collect()
    }

    #[test]
    fn opus_voip_roundtrip_packet_inspection_and_plc() {
        let mut enc = OpusEncoder::new(48_000, 1, OPUS_APPLICATION_VOIP).unwrap();
        assert_eq!(enc.ctl_set_int(OPUS_SET_VBR_REQUEST, 0), OPUS_OK);
        assert_eq!(enc.ctl_set_int(OPUS_SET_BITRATE_REQUEST, 32_000), OPUS_OK);
        assert_eq!(enc.ctl_set_int(OPUS_SET_COMPLEXITY_REQUEST, 4), OPUS_OK);
        assert_eq!(
            enc.ctl_set_int(OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_VOICE),
            OPUS_OK
        );
        assert_eq!(enc.ctl_set_int(OPUS_SET_INBAND_FEC_REQUEST, 1), OPUS_OK);
        assert_eq!(
            enc.ctl_set_int(OPUS_SET_PACKET_LOSS_PERC_REQUEST, 5),
            OPUS_OK
        );
        assert_eq!(enc.ctl_get_int(OPUS_GET_BITRATE_REQUEST).unwrap(), 32_000);

        let mut dec = OpusDecoder::new(48_000, 1).unwrap();
        let pcm = synth_sine(960, 48_000.0, 440.0, 12_000.0);
        let mut encoded = vec![0u8; 1024];

        // Warm up encoder slightly, then inspect and decode
        let mut last_len = 0;
        for _ in 0..5 {
            last_len = enc.encode(&pcm, 960, &mut encoded).unwrap();
            assert!(last_len > 2);
        }
        let packet = &encoded[..last_len];
        assert_eq!(packet_get_nb_frames(packet), 1);
        assert_eq!(packet_get_samples_per_frame(packet, 48_000), 960);

        let mut out_f = vec![0.0f32; 5760];
        let n_f = dec
            .decode_float(Some(packet), &mut out_f, 5760, false)
            .unwrap();
        assert_eq!(n_f, 960);
        let energy: f32 = out_f[..n_f].iter().map(|s| s * s).sum();
        assert!(energy > 1.0, "decoded float signal should be non-silent");

        let mut out_s = vec![0i16; 960];
        let n_s = dec
            .decode_short(Some(packet), &mut out_s, 960, false)
            .unwrap();
        assert_eq!(n_s, 960);

        let plc_n = dec.decode_float(None, &mut out_f, 480, false).unwrap();
        assert_eq!(plc_n, 480);
    }

    #[test]
    fn speex_jitter_buffer_reordering_and_controls() {
        let mut jb = JitterBuffer::new(480).unwrap();
        assert_eq!(jb.ctl_set_int(JITTER_BUFFER_SET_MARGIN, 7 * 480), 0);

        jb.put(b"pkt-0", 0, 480, 0, 0);
        jb.put(b"pkt-2", 960, 480, 2, 2);
        jb.put(b"pkt-1", 480, 480, 1, 1);

        let avail = jb.ctl_get_int(JITTER_BUFFER_GET_AVAILABLE_COUNT).unwrap();
        assert_eq!(avail, 3);

        let mut buf = [0u8; 256];
        for (idx, expected) in [b"pkt-0", b"pkt-1", b"pkt-2"].iter().enumerate() {
            let outcome = jb.get(&mut buf, 480);
            assert_eq!(outcome.status, JITTER_BUFFER_OK);
            assert_eq!(&buf[..outcome.len as usize], *expected);
            assert_eq!(outcome.user_data, idx as u32);
            jb.tick();
        }
        assert_eq!(jb.pointer_timestamp(), 1440);
        jb.update_delay();

        let missing = jb.get(&mut buf, 480);
        assert_ne!(missing.status, JITTER_BUFFER_OK);

        jb.reset();
        assert_eq!(
            jb.ctl_get_int(JITTER_BUFFER_GET_AVAILABLE_COUNT).unwrap(),
            0
        );
    }

    #[test]
    fn speex_preprocessor_applies_mumla_profile() {
        let mut pp = SpeexPreprocessor::new(480, 48_000).unwrap();
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_VAD, 0), 0);
        // Speex is built with FIXED_POINT (matching Android.mk), so AGC ctls return -1 while denoise/dereverb are active.
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_AGC, 1), -1);
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_DENOISE, 1), 0);
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_DEREVERB, 1), 0);
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_AGC_TARGET, 30_000), -1);
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, -30), 0);
        assert_eq!(pp.ctl_set_int(SPEEX_PREPROCESS_SET_PROB_START, 99), 0);

        for _ in 0..20 {
            let mut pcm = synth_sine(480, 48_000.0, 500.0, 8_000.0);
            pp.run(&mut pcm);
            assert!(pcm.iter().any(|&s| s != 0));
        }
    }

    #[test]
    fn speex_resampler_16k_to_48k() {
        let mut rs = SpeexResampler::new(1, 16_000, 48_000, 3).unwrap();
        let input = synth_sine(160, 16_000.0, 440.0, 10_000.0);
        let mut output = vec![0i16; 480];
        assert_eq!(
            rs.process_int(0, &input, &mut output),
            RESAMPLER_ERR_SUCCESS
        );
        // After filter startup delay, resampled buffer carries non-zero audio
        let input2 = synth_sine(160, 16_000.0, 440.0, 10_000.0);
        assert_eq!(
            rs.process_int(0, &input2, &mut output),
            RESAMPLER_ERR_SUCCESS
        );
        assert!(output.iter().any(|&s| s != 0));
    }

    #[test]
    fn speex_uwb_decoder_handles_plc() {
        let mut dec = SpeexDecoder::new().unwrap();
        let mut out_f = vec![0.0f32; 640];
        let mut out_s = vec![0i16; 640];
        assert_eq!(dec.decode_float(None, &mut out_f, 640).unwrap(), 640);
        assert_eq!(dec.decode_short(None, &mut out_s, 640).unwrap(), 640);
    }

    #[test]
    fn rnnoise_suppresses_stationary_noise_and_preserves_speech_tone() {
        let mut denoiser = RnnoiseDenoiser::new();
        assert_eq!(RNNOISE_FRAME_SIZE, 480);

        // Deterministic pseudo-random white noise (~ +/- 1500 amplitude)
        let mut state: u32 = 0x1234_5678;
        let mut next_noise_sample = || -> i16 {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            ((state >> 16) as i16) / 22
        };

        let mut last_noise_rms = f64::MAX;
        let mut initial_noise_rms = 0.0;
        for frame_idx in 0..50 {
            let mut frame: Vec<i16> = (0..RNNOISE_FRAME_SIZE)
                .map(|_| next_noise_sample())
                .collect();
            if frame_idx == 0 {
                initial_noise_rms =
                    (frame.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / 480.0).sqrt();
            }
            let vad = denoiser.process_in_place(&mut frame).unwrap();
            assert!((0.0..=1.0).contains(&vad));
            last_noise_rms =
                (frame.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / 480.0).sqrt();
        }
        assert!(
            last_noise_rms < initial_noise_rms * 0.6,
            "expected RNNoise to attenuate noise: initial={initial_noise_rms:.1}, attenuated={last_noise_rms:.1}"
        );

        // Feed voiced-band tone and verify output remains strong
        let mut voiced_rms = 0.0;
        for _ in 0..10 {
            let mut tone = synth_sine(RNNOISE_FRAME_SIZE, 48_000.0, 300.0, 6_000.0);
            let vad = denoiser.process_in_place(&mut tone).unwrap();
            assert!((0.0..=1.0).contains(&vad));
            voiced_rms =
                (tone.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / 480.0).sqrt();
        }
        assert!(
            voiced_rms > 1_500.0,
            "expected voiced tone to stay audible, rms={voiced_rms:.1}"
        );
    }

    #[test]
    fn opus_voice_packet_has_the_mumble_client_layout() {
        // Header (type 4 << 5 | 5-bit target), seq varint, length varint with bit 13 as the
        // terminator, payload: the layout Java's AudioRecord path also sends through this.
        let mut out = [0u8; 16];
        let n = build_mumble_opus_udp_packet(3, 300, &[1, 2, 3], false, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x83, 0x81, 0x2C, 0x03, 1, 2, 3]);
        let n = build_mumble_opus_udp_packet(0x3F, 0, &[9], true, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x9F, 0x00, 0xA0, 0x01, 9]);
        let n = build_mumble_opus_udp_packet(0, 5, &[], true, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x80, 0x05, 0xA0, 0x00]);
        // Too small an output buffer is refused, not truncated.
        assert!(build_mumble_opus_udp_packet(0, 0, &[1, 2, 3], false, &mut out[..4]).is_none());
    }

    #[test]
    fn mumble_varint_decodes_positive_negative_and_wide_values() {
        assert_eq!(parse_mumble_varint(&[0x00]), Some((0, 1)));
        assert_eq!(parse_mumble_varint(&[0x7F]), Some((127, 1)));
        assert_eq!(parse_mumble_varint(&[0x81, 0x2C]), Some((300, 2)));
        assert_eq!(
            parse_mumble_varint(&[0xC1, 0x00, 0x05]),
            Some(((1 << 16) + 5, 3))
        );
        assert_eq!(parse_mumble_varint(&[0xFD]), Some((-2, 1)));
        assert_eq!(parse_mumble_varint(&[0xF8, 0x05]), Some((!5, 2)));
        assert_eq!(parse_mumble_varint(&[0xF8, 0xF8, 0x01]), None);
    }

    #[test]
    fn mixer_combines_and_clips_float_sources_to_short() {
        let s1 = [0.5f32, -0.5, 0.8, -0.9];
        let s2 = [0.25f32, 0.25, 0.8, -0.9];
        let mut out = [0i16; 4];
        let mut accum = Vec::new();
        mix_float_to_short(&[&s1, &s2], &mut out, &mut accum);
        assert!((out[0] - (0.75 * 32767.0) as i16).abs() <= 1);
        assert!((out[1] - (-0.25 * 32767.0) as i16).abs() <= 1);
        assert_eq!(out[2], i16::MAX);
        assert_eq!(out[3], -i16::MAX);
    }

    #[test]
    fn voice_tx_pipeline_accumulates_and_encodes() {
        let mut pipe = VoiceTxPipeline::new(48_000, 1, 480, 2, 32_000, true).unwrap();
        // VBR (OPUS_GET_VBR_REQUEST = 4007) on, DTX (4017) off, in-band FEC (4013) on.
        assert_eq!(pipe.ctl_get_int(4007).unwrap(), 1);
        assert_eq!(pipe.ctl_get_int(4017).unwrap(), 0);
        assert_eq!(pipe.ctl_get_int(4013).unwrap(), 1);
        let frame = synth_sine(480, 48_000.0, 440.0, 8_000.0);
        let mut out = [0u8; 1024];

        assert_eq!(pipe.push_and_encode(&frame, &mut out).unwrap(), 0);
        assert_eq!(pipe.buffered_frames(), 1);
        let len = pipe.push_and_encode(&frame, &mut out).unwrap();
        assert!(len > 2);
        assert_eq!(pipe.buffered_frames(), 0);

        assert_eq!(pipe.push_and_encode(&frame, &mut out).unwrap(), 0);
        let flushed_len = pipe.flush_and_encode(&mut out).unwrap();
        assert!(flushed_len > 2);
        assert_eq!(pipe.flush_and_encode(&mut out).unwrap(), 0);
    }
}
