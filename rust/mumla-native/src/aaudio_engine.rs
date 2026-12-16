//! Low-latency native Android AAudio output engine backed directly by `RxMixerEngine`.
//! Dynamically loads `libaaudio.so` via `dlopen`/`dlsym` (API 26+) so non-Android host JVMs
//! and legacy devices seamlessly fall back to `AudioTrack`.

#[cfg(target_os = "android")]
mod android_impl {
    use std::collections::VecDeque;
    use std::ffi::{CStr, c_void};
    use std::ptr::{NonNull, null_mut};
    use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering};
    use std::sync::{Arc, Condvar, Mutex, OnceLock};
    use std::time::Duration;

    use crate::jni_audio::RxMixerSlot;

    const MIX_CHUNK_SAMPLES: usize = 960; // 20 ms @ 48 kHz mono

    struct AaudioSharedState {
        rx_slot: Arc<RxMixerSlot>,
        events: Mutex<VecDeque<(i32, u8)>>,
        event_cv: Condvar,
        running: AtomicBool,
        stream_active: AtomicBool,
        disconnected: AtomicBool,
        missing_frames: AtomicI64,
        decode_avg_us: AtomicI64,
        xrun_count: AtomicI64,
        idle_chunks: AtomicU32,
    }

    impl AaudioSharedState {
        fn push_events_nonblocking(&self, evts: &[(i32, u8)]) {
            if evts.is_empty() {
                return;
            }
            if let Ok(mut q) = self.events.try_lock() {
                for &e in evts {
                    if q.len() < 64 {
                        q.push_back(e);
                    }
                }
                self.event_cv.notify_all();
            }
        }
    }

    const AAUDIO_OK: i32 = 0;
    const AAUDIO_DIRECTION_OUTPUT: i32 = 0;
    const AAUDIO_FORMAT_PCM_I16: i32 = 1;
    const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
    const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
    const AAUDIO_CONTENT_TYPE_SPEECH: i32 = 1;
    const AAUDIO_CALLBACK_RESULT_CONTINUE: i32 = 0;
    const AAUDIO_CALLBACK_RESULT_STOP: i32 = 1;

    #[repr(C)]
    struct AAudioStreamBuilder {
        _private: [u8; 0],
    }

    #[repr(C)]
    struct AAudioStream {
        _private: [u8; 0],
    }

    type FnCreateStreamBuilder = unsafe extern "C" fn(*mut *mut AAudioStreamBuilder) -> i32;
    type FnBuilderSetI32 = unsafe extern "C" fn(*mut AAudioStreamBuilder, i32);
    type FnDataCallback = unsafe extern "C" fn(
        *mut AAudioStream,
        *mut c_void,
        *mut c_void,
        i32,
    ) -> i32;
    type FnErrorCallback = unsafe extern "C" fn(
        *mut AAudioStream,
        *mut c_void,
        i32,
    );
    type FnBuilderSetDataCb =
        unsafe extern "C" fn(*mut AAudioStreamBuilder, FnDataCallback, *mut c_void);
    type FnBuilderSetErrorCb =
        unsafe extern "C" fn(*mut AAudioStreamBuilder, FnErrorCallback, *mut c_void);
    type FnBuilderOpenStream =
        unsafe extern "C" fn(*mut AAudioStreamBuilder, *mut *mut AAudioStream) -> i32;
    type FnBuilderDelete = unsafe extern "C" fn(*mut AAudioStreamBuilder) -> i32;
    type FnStreamOp = unsafe extern "C" fn(*mut AAudioStream) -> i32;
    type FnStreamSetBufferSize = unsafe extern "C" fn(*mut AAudioStream, i32) -> i32;

    struct AaudioApi {
        create_builder: FnCreateStreamBuilder,
        set_direction: FnBuilderSetI32,
        set_sample_rate: FnBuilderSetI32,
        set_channel_count: FnBuilderSetI32,
        set_format: FnBuilderSetI32,
        set_sharing_mode: FnBuilderSetI32,
        set_performance_mode: FnBuilderSetI32,
        set_usage: Option<FnBuilderSetI32>,
        set_content_type: Option<FnBuilderSetI32>,
        set_data_callback: FnBuilderSetDataCb,
        set_error_callback: FnBuilderSetErrorCb,
        open_stream: FnBuilderOpenStream,
        delete_builder: FnBuilderDelete,
        request_start: FnStreamOp,
        request_stop: FnStreamOp,
        close_stream: FnStreamOp,
        get_frames_per_burst: FnStreamOp,
        set_buffer_size: FnStreamSetBufferSize,
        get_xrun_count: FnStreamOp,
    }

    // SAFETY: Function pointers resolved from `libaaudio.so` are process-global and thread-safe.
    unsafe impl Send for AaudioApi {}
    // SAFETY: Function pointers resolved from `libaaudio.so` are process-global and thread-safe.
    unsafe impl Sync for AaudioApi {}

    unsafe fn load_sym<T>(handle: *mut c_void, name: &CStr) -> Option<T> {
        let ptr = unsafe { libc::dlsym(handle, name.as_ptr()) };
        if ptr.is_null() {
            None
        } else {
            Some(unsafe { std::mem::transmute_copy(&ptr) })
        }
    }

    fn aaudio_api() -> Option<&'static AaudioApi> {
        static API: OnceLock<Option<AaudioApi>> = OnceLock::new();
        API.get_or_init(|| {
            // SAFETY: Opens Android system `libaaudio.so` once for the lifetime of the process.
            let handle = unsafe { libc::dlopen(c"libaaudio.so".as_ptr(), libc::RTLD_NOW) };
            if handle.is_null() {
                return None;
            }
            // SAFETY: Each symbol is checked for null and cast to its exact NDK `AAudio.h` signature.
            unsafe {
                Some(AaudioApi {
                    create_builder: load_sym(handle, c"AAudio_createStreamBuilder")?,
                    set_direction: load_sym(handle, c"AAudioStreamBuilder_setDirection")?,
                    set_sample_rate: load_sym(handle, c"AAudioStreamBuilder_setSampleRate")?,
                    set_channel_count: load_sym(handle, c"AAudioStreamBuilder_setChannelCount")?,
                    set_format: load_sym(handle, c"AAudioStreamBuilder_setFormat")?,
                    set_sharing_mode: load_sym(handle, c"AAudioStreamBuilder_setSharingMode")?,
                    set_performance_mode: load_sym(handle, c"AAudioStreamBuilder_setPerformanceMode")?,
                    set_usage: load_sym(handle, c"AAudioStreamBuilder_setUsage"),
                    set_content_type: load_sym(handle, c"AAudioStreamBuilder_setContentType"),
                    set_data_callback: load_sym(handle, c"AAudioStreamBuilder_setDataCallback")?,
                    set_error_callback: load_sym(handle, c"AAudioStreamBuilder_setErrorCallback")?,
                    open_stream: load_sym(handle, c"AAudioStreamBuilder_openStream")?,
                    delete_builder: load_sym(handle, c"AAudioStreamBuilder_delete")?,
                    request_start: load_sym(handle, c"AAudioStream_requestStart")?,
                    request_stop: load_sym(handle, c"AAudioStream_requestStop")?,
                    close_stream: load_sym(handle, c"AAudioStream_close")?,
                    get_frames_per_burst: load_sym(handle, c"AAudioStream_getFramesPerBurst")?,
                    set_buffer_size: load_sym(handle, c"AAudioStream_setBufferSizeInFrames")?,
                    get_xrun_count: load_sym(handle, c"AAudioStream_getXRunCount")?,
                })
            }
        })
        .as_ref()
    }

    struct CallbackContext {
        shared: Arc<AaudioSharedState>,
        pcm_buf: [i16; MIX_CHUNK_SAMPLES],
        pcm_pos: usize,
        pcm_len: usize,
        events_scratch: Vec<(i32, u8)>,
    }

    unsafe extern "C" fn data_callback(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> i32 {
        if user_data.is_null() || audio_data.is_null() || num_frames <= 0 {
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        // SAFETY: `user_data` points to `CallbackContext` owned by `AaudioOutputEngine` until stream close.
        let ctx = unsafe { &mut *user_data.cast::<CallbackContext>() };
        if !ctx.shared.running.load(Ordering::Relaxed) {
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        let n_frames = usize::try_from(num_frames).unwrap_or(0);
        // SAFETY: AAudio guarantees `audio_data` holds `num_frames` mono `i16` samples.
        let out = unsafe { std::slice::from_raw_parts_mut(audio_data.cast::<i16>(), n_frames) };

        if let Some(api) = aaudio_api() {
            // SAFETY: `stream` is active during its data callback.
            let xruns = unsafe { (api.get_xrun_count)(stream) };
            if xruns >= 0 {
                ctx.shared.xrun_count.store(i64::from(xruns), Ordering::Relaxed);
            }
        }

        let mut written = 0usize;
        while written < n_frames {
            if ctx.pcm_pos >= ctx.pcm_len {
                let produced = if let Ok(mut engine) = ctx.shared.rx_slot.engine.try_lock() {
                    ctx.events_scratch.clear();
                    let ok = engine.mix_next_frame(&mut ctx.pcm_buf, &mut ctx.events_scratch);
                    ctx.shared
                        .missing_frames
                        .store(i64::try_from(engine.jitter_missing_frames()).unwrap_or(i64::MAX), Ordering::Relaxed);
                    ctx.shared
                        .decode_avg_us
                        .store(i64::try_from(engine.decode_avg_us()).unwrap_or(i64::MAX), Ordering::Relaxed);
                    if !ctx.events_scratch.is_empty() {
                        ctx.shared.push_events_nonblocking(&ctx.events_scratch);
                    }
                    ok
                } else {
                    // Brief lock contention: output one silence chunk rather than blocking RT audio thread.
                    ctx.pcm_buf.fill(0);
                    ctx.pcm_pos = 0;
                    ctx.pcm_len = MIX_CHUNK_SAMPLES;
                    continue;
                };

                if produced {
                    ctx.shared.idle_chunks.store(0, Ordering::Relaxed);
                    ctx.pcm_pos = 0;
                    ctx.pcm_len = MIX_CHUNK_SAMPLES;
                } else {
                    out[written..].fill(0);
                    let idle = ctx.shared.idle_chunks.fetch_add(1, Ordering::Relaxed) + 1;
                    if idle >= 4 {
                        ctx.shared.stream_active.store(false, Ordering::Release);
                        ctx.shared.event_cv.notify_all();
                        return AAUDIO_CALLBACK_RESULT_STOP;
                    }
                    return AAUDIO_CALLBACK_RESULT_CONTINUE;
                }
            }

            let avail = ctx.pcm_len - ctx.pcm_pos;
            let to_copy = avail.min(n_frames - written);
            out[written..written + to_copy]
                .copy_from_slice(&ctx.pcm_buf[ctx.pcm_pos..ctx.pcm_pos + to_copy]);
            ctx.pcm_pos += to_copy;
            written += to_copy;
        }
        AAUDIO_CALLBACK_RESULT_CONTINUE
    }

    unsafe extern "C" fn error_callback(
        _stream: *mut AAudioStream,
        user_data: *mut c_void,
        _error: i32,
    ) {
        if user_data.is_null() {
            return;
        }
        // SAFETY: `user_data` points to `CallbackContext` owned until stream close.
        let ctx = unsafe { &*user_data.cast::<CallbackContext>() };
        ctx.shared.stream_active.store(false, Ordering::Release);
        ctx.shared.disconnected.store(true, Ordering::Release);
        ctx.shared.event_cv.notify_all();
        if let Ok(mut pending) = ctx.shared.rx_slot.wake_lock.lock() {
            *pending = true;
            ctx.shared.rx_slot.wake_cv.notify_all();
        }
    }

    pub struct AaudioOutputEngine {
        stream: NonNull<AAudioStream>,
        ctx_ptr: *mut CallbackContext,
        shared: Arc<AaudioSharedState>,
        stream_op_lock: Mutex<()>,
    }

    // SAFETY: `AaudioOutputEngine` synchronizes stream start/stop/close via `stream_op_lock` and drops `ctx_ptr` after `close_stream`.
    unsafe impl Send for AaudioOutputEngine {}
    // SAFETY: `AaudioOutputEngine` synchronizes stream operations via `Mutex`.
    unsafe impl Sync for AaudioOutputEngine {}

    impl AaudioOutputEngine {
        pub(crate) fn create(rx_slot: Arc<RxMixerSlot>, usage: i32) -> Option<Self> {
            let api = aaudio_api()?;
            let shared = Arc::new(AaudioSharedState {
                rx_slot,
                events: Mutex::new(VecDeque::with_capacity(16)),
                event_cv: Condvar::new(),
                running: AtomicBool::new(true),
                stream_active: AtomicBool::new(false),
                disconnected: AtomicBool::new(false),
                missing_frames: AtomicI64::new(0),
                decode_avg_us: AtomicI64::new(0),
                xrun_count: AtomicI64::new(0),
                idle_chunks: AtomicU32::new(0),
            });
            let ctx = Box::new(CallbackContext {
                shared: Arc::clone(&shared),
                pcm_buf: [0i16; MIX_CHUNK_SAMPLES],
                pcm_pos: MIX_CHUNK_SAMPLES,
                pcm_len: MIX_CHUNK_SAMPLES,
                events_scratch: Vec::with_capacity(8),
            });
            let ctx_ptr = Box::into_raw(ctx);

            let mut builder: *mut AAudioStreamBuilder = null_mut();
            // SAFETY: Valid output pointer to `create_builder`.
            if unsafe { (api.create_builder)(&mut builder) } != AAUDIO_OK || builder.is_null() {
                // SAFETY: `ctx_ptr` not yet passed to any opened stream.
                unsafe { drop(Box::from_raw(ctx_ptr)) };
                return None;
            }

            // SAFETY: `builder` is valid; configuring 48 kHz mono PCM16 low-latency output.
            unsafe {
                (api.set_direction)(builder, AAUDIO_DIRECTION_OUTPUT);
                (api.set_sample_rate)(builder, 48_000);
                (api.set_channel_count)(builder, 1);
                (api.set_format)(builder, AAUDIO_FORMAT_PCM_I16);
                (api.set_sharing_mode)(builder, AAUDIO_SHARING_MODE_SHARED);
                (api.set_performance_mode)(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
                if let Some(set_usage) = api.set_usage {
                    set_usage(builder, usage);
                }
                if let Some(set_ct) = api.set_content_type {
                    set_ct(builder, AAUDIO_CONTENT_TYPE_SPEECH);
                }
                (api.set_data_callback)(builder, data_callback, ctx_ptr.cast());
                (api.set_error_callback)(builder, error_callback, ctx_ptr.cast());
            }

            let mut stream_ptr: *mut AAudioStream = null_mut();
            // SAFETY: Opens the configured AAudio stream and deletes the builder immediately after.
            let open_rc = unsafe { (api.open_stream)(builder, &mut stream_ptr) };
            // SAFETY: Always delete builder.
            unsafe { (api.delete_builder)(builder) };

            if open_rc != AAUDIO_OK || stream_ptr.is_null() {
                // SAFETY: Stream was not opened; reclaim `ctx_ptr`.
                unsafe { drop(Box::from_raw(ctx_ptr)) };
                return None;
            }

            // Tune buffer size to 2x framesPerBurst for ultra-low latency without excessive xruns.
            // SAFETY: `stream_ptr` is an opened AAudio stream.
            unsafe {
                let burst = (api.get_frames_per_burst)(stream_ptr);
                if burst > 0 {
                    let _ = (api.set_buffer_size)(stream_ptr, burst * 2);
                }
            }

            Some(Self {
                stream: NonNull::new(stream_ptr)?,
                ctx_ptr,
                shared,
                stream_op_lock: Mutex::new(()),
            })
        }

        pub fn start(&self) -> bool {
            let Some(api) = aaudio_api() else {
                return false;
            };
            let Ok(_guard) = self.stream_op_lock.lock() else {
                return false;
            };
            if self.shared.disconnected.load(Ordering::Acquire) {
                return false;
            }
            if self.shared.stream_active.load(Ordering::Acquire) {
                return true;
            }
            self.shared.idle_chunks.store(0, Ordering::Relaxed);
            // SAFETY: `self.stream` is a live AAudio stream guarded by `stream_op_lock`.
            let rc = unsafe { (api.request_start)(self.stream.as_ptr()) };
            if rc == AAUDIO_OK {
                self.shared.stream_active.store(true, Ordering::Release);
                true
            } else {
                false
            }
        }

        pub fn stop(&self) {
            let Some(api) = aaudio_api() else {
                return;
            };
            if let Ok(_guard) = self.stream_op_lock.lock()
                && self.shared.stream_active.swap(false, Ordering::AcqRel)
            {
                // SAFETY: `self.stream` is a live AAudio stream guarded by `stream_op_lock`.
                unsafe {
                    let _ = (api.request_stop)(self.stream.as_ptr());
                }
            }
        }

        /// Waits for talk events or stream state transitions.
        /// Returns `(events, is_stream_active, is_disconnected, stats)`.
        pub fn poll_events(&self, timeout_ms: i64) -> (Vec<(i32, u8)>, bool, bool, [i64; 3]) {
            let mut out = Vec::new();
            if let Ok(mut q) = self.shared.events.lock() {
                if q.is_empty()
                    && self.shared.running.load(Ordering::Acquire)
                    && !self.shared.disconnected.load(Ordering::Acquire)
                    && timeout_ms != 0
                {
                    let wait_dur = Duration::from_millis(u64::try_from(timeout_ms.max(1)).unwrap_or(100));
                    q = match self.shared.event_cv.wait_timeout(q, wait_dur) {
                        Ok((guard, _)) => guard,
                        Err(p) => p.into_inner().0,
                    };
                }
                while let Some(ev) = q.pop_front() {
                    out.push(ev);
                }
            }
            let active = self.shared.stream_active.load(Ordering::Acquire);
            let disc = self.shared.disconnected.load(Ordering::Acquire);
            let stats = [
                self.shared.missing_frames.load(Ordering::Relaxed),
                self.shared.decode_avg_us.load(Ordering::Relaxed),
                self.shared.xrun_count.load(Ordering::Relaxed),
            ];
            (out, active, disc, stats)
        }
    }

    impl Drop for AaudioOutputEngine {
        fn drop(&mut self) {
            self.shared.running.store(false, Ordering::Release);
            self.shared.event_cv.notify_all();
            if let Some(api) = aaudio_api() {
                let _guard = self.stream_op_lock.lock();
                // SAFETY: Closing `self.stream` joins any in-flight callbacks before freeing `ctx_ptr`.
                unsafe {
                    if self.shared.stream_active.swap(false, Ordering::AcqRel) {
                        let _ = (api.request_stop)(self.stream.as_ptr());
                    }
                    let _ = (api.close_stream)(self.stream.as_ptr());
                }
            }
            // SAFETY: Stream has been closed so `data_callback`/`error_callback` cannot run again.
            unsafe {
                drop(Box::from_raw(self.ctx_ptr));
            }
        }
    }
}

#[cfg(not(target_os = "android"))]
mod host_stub {
    use std::sync::Arc;
    use crate::jni_audio::RxMixerSlot;

    pub(crate) struct AaudioOutputEngine;

    impl AaudioOutputEngine {
        pub(crate) fn create(_rx_slot: Arc<RxMixerSlot>, _usage: i32) -> Option<Self> {
            None
        }

        pub(crate) fn start(&self) -> bool {
            false
        }

        pub(crate) fn stop(&self) {}

        pub(crate) fn poll_events(&self, _timeout_ms: i64) -> (Vec<(i32, u8)>, bool, bool, [i64; 3]) {
            (Vec::new(), false, true, [0; 3])
        }
    }
}

#[cfg(target_os = "android")]
pub(crate) use android_impl::AaudioOutputEngine;
#[cfg(not(target_os = "android"))]
pub(crate) use host_stub::AaudioOutputEngine;
