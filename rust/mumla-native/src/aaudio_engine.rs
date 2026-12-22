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

    use crate::rx_mixer_registry::RxMixerSlot;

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
    const AAUDIO_DIRECTION_INPUT: i32 = 1;
    const AAUDIO_FORMAT_PCM_I16: i32 = 1;
    const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
    const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
    const AAUDIO_CONTENT_TYPE_SPEECH: i32 = 1;
    // VOICE_RECOGNITION (6) asks the HAL for a flat, unprocessed-as-possible capture path (no
    // vendor NS/AGC), so the server-side DeepFilterNet3 is the only denoiser in the chain.
    // VOICE_COMMUNICATION (7) would enable Qualcomm hardware NS/AGC and fight the server AI.
    // System AEC / Bluetooth SCO sessions never use this engine (AudioHandler falls back to
    // the Java AudioRecord path for them).
    const AAUDIO_INPUT_PRESET_VOICE_RECOGNITION: i32 = 6;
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
    type FnDataCallback =
        unsafe extern "C" fn(*mut AAudioStream, *mut c_void, *mut c_void, i32) -> i32;
    type FnErrorCallback = unsafe extern "C" fn(*mut AAudioStream, *mut c_void, i32);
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
        set_input_preset: Option<FnBuilderSetI32>,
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
                    set_performance_mode: load_sym(
                        handle,
                        c"AAudioStreamBuilder_setPerformanceMode",
                    )?,
                    set_usage: load_sym(handle, c"AAudioStreamBuilder_setUsage"),
                    set_content_type: load_sym(handle, c"AAudioStreamBuilder_setContentType"),
                    set_input_preset: load_sym(handle, c"AAudioStreamBuilder_setInputPreset"),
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
                ctx.shared
                    .xrun_count
                    .store(i64::from(xruns), Ordering::Relaxed);
            }
        }

        let mut written = 0usize;
        while written < n_frames {
            if ctx.pcm_pos >= ctx.pcm_len {
                let produced = if let Ok(mut engine) = ctx.shared.rx_slot.engine.try_lock() {
                    ctx.events_scratch.clear();
                    let ok = engine.mix_next_frame(&mut ctx.pcm_buf, &mut ctx.events_scratch);
                    ctx.shared.missing_frames.store(
                        i64::try_from(engine.jitter_missing_frames()).unwrap_or(i64::MAX),
                        Ordering::Relaxed,
                    );
                    ctx.shared.decode_avg_us.store(
                        i64::try_from(engine.decode_avg_us()).unwrap_or(i64::MAX),
                        Ordering::Relaxed,
                    );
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
                    let wait_dur =
                        Duration::from_millis(u64::try_from(timeout_ms.max(1)).unwrap_or(100));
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

    // =====================================================================
    // AAudio Low-Latency Input Engine (Capture -> VoiceTxPipeline -> UDP)
    // =====================================================================

    const TX_FRAME_SIZE: usize = 480; // 10 ms @ 48 kHz mono

    struct InputSharedState {
        pipeline: Mutex<mumla_audio::VoiceTxPipeline>,
        running: AtomicBool,
        stream_active: AtomicBool,
        disconnected: AtomicBool,
        transmitting: AtomicBool,
        muted: AtomicBool,
        target_id: std::sync::atomic::AtomicU8,
        amplitude_boost_bits: AtomicU32,
        udp_handle: AtomicI64,
        frame_counter: AtomicI64,
        encode_avg_us: AtomicI64,
        fallback_packets: Mutex<VecDeque<Vec<u8>>>,
    }

    struct InputCallbackContext {
        shared: Arc<InputSharedState>,
        pcm_accum: [i16; TX_FRAME_SIZE],
        pcm_pos: usize,
        udp_scratch: [u8; 1024],
    }

    unsafe extern "C" fn input_data_callback(
        _stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> i32 {
        if user_data.is_null() || audio_data.is_null() || num_frames <= 0 {
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        // SAFETY: `user_data` points to `InputCallbackContext` owned until stream close.
        let ctx = unsafe { &mut *user_data.cast::<InputCallbackContext>() };
        if !ctx.shared.running.load(Ordering::Relaxed) {
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        if !ctx.shared.transmitting.load(Ordering::Acquire)
            || ctx.shared.muted.load(Ordering::Acquire)
        {
            ctx.pcm_pos = 0;
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }

        let n_frames = usize::try_from(num_frames).unwrap_or(0);
        // SAFETY: AAudio guarantees `audio_data` holds `num_frames` mono `i16` samples.
        let samples = unsafe { std::slice::from_raw_parts(audio_data.cast::<i16>(), n_frames) };

        let mut read_pos = 0usize;
        while read_pos < n_frames {
            let need = TX_FRAME_SIZE - ctx.pcm_pos;
            let take = need.min(n_frames - read_pos);
            ctx.pcm_accum[ctx.pcm_pos..ctx.pcm_pos + take]
                .copy_from_slice(&samples[read_pos..read_pos + take]);
            ctx.pcm_pos += take;
            read_pos += take;

            if ctx.pcm_pos == TX_FRAME_SIZE {
                ctx.pcm_pos = 0;
                let boost = f32::from_bits(ctx.shared.amplitude_boost_bits.load(Ordering::Relaxed));
                let target = ctx.shared.target_id.load(Ordering::Relaxed);
                let udp_handle = ctx.shared.udp_handle.load(Ordering::Acquire);
                let start = std::time::Instant::now();
                let mut fc = ctx.shared.frame_counter.load(Ordering::Relaxed);
                if let Ok(mut pipe) = ctx.shared.pipeline.try_lock() {
                    if !ctx.shared.transmitting.load(Ordering::Acquire) {
                        continue;
                    }
                    let enc_res = pipe.encode_mumble_udp_packet(
                        &ctx.pcm_accum,
                        boost,
                        target,
                        &mut fc,
                        &mut ctx.udp_scratch,
                    );
                    ctx.shared.frame_counter.store(fc, Ordering::Relaxed);
                    if let Ok(udp_len) = enc_res
                        && udp_len > 0
                    {
                        let elapsed_us =
                            i64::try_from(start.elapsed().as_micros()).unwrap_or(i64::MAX);
                        let prev = ctx.shared.encode_avg_us.load(Ordering::Relaxed);
                        let ema = if prev == 0 {
                            elapsed_us
                        } else {
                            (prev * 7 + elapsed_us) / 8
                        };
                        ctx.shared.encode_avg_us.store(ema, Ordering::Relaxed);
                        if udp_handle > 0 {
                            let _ = crate::udp_engine::send_voice_packet(
                                udp_handle,
                                &ctx.udp_scratch[..udp_len],
                            );
                        } else if let Ok(mut q) = ctx.shared.fallback_packets.lock()
                            && q.len() < 32
                        {
                            // Blocking lock (held only for a push/pop by the TCP drain thread):
                            // `try_lock` silently dropped voice frames under contention.
                            q.push_back(ctx.udp_scratch[..udp_len].to_vec());
                        }
                    }
                } else {
                    continue;
                }
            }
        }
        AAUDIO_CALLBACK_RESULT_CONTINUE
    }

    unsafe extern "C" fn input_error_callback(
        _stream: *mut AAudioStream,
        user_data: *mut c_void,
        _error: i32,
    ) {
        if user_data.is_null() {
            return;
        }
        // SAFETY: `user_data` points to `InputCallbackContext` owned until stream close.
        let ctx = unsafe { &*user_data.cast::<InputCallbackContext>() };
        ctx.shared.stream_active.store(false, Ordering::Release);
        ctx.shared.disconnected.store(true, Ordering::Release);
    }

    pub struct AaudioInputEngine {
        stream: NonNull<AAudioStream>,
        ctx_ptr: *mut InputCallbackContext,
        shared: Arc<InputSharedState>,
        stream_op_lock: Mutex<()>,
    }

    // SAFETY: Synchronizes all stream calls via `stream_op_lock` and closes stream before dropping `ctx_ptr`.
    unsafe impl Send for AaudioInputEngine {}
    // SAFETY: Synchronizes all stream calls via `Mutex`.
    unsafe impl Sync for AaudioInputEngine {}

    impl AaudioInputEngine {
        pub(crate) fn create(
            sample_rate: i32,
            frames_per_packet: usize,
            bitrate: i32,
            enable_rnnoise: bool,
            udp_handle: i64,
        ) -> Option<Self> {
            if sample_rate != 48_000 {
                return None;
            }
            let api = aaudio_api()?;
            let pipeline = mumla_audio::VoiceTxPipeline::new(
                sample_rate,
                1,
                TX_FRAME_SIZE,
                frames_per_packet,
                bitrate,
                enable_rnnoise,
            )
            .ok()?;

            let shared = Arc::new(InputSharedState {
                pipeline: Mutex::new(pipeline),
                running: AtomicBool::new(true),
                stream_active: AtomicBool::new(false),
                disconnected: AtomicBool::new(false),
                transmitting: AtomicBool::new(false),
                muted: AtomicBool::new(false),
                target_id: std::sync::atomic::AtomicU8::new(0),
                amplitude_boost_bits: AtomicU32::new(1.0f32.to_bits()),
                udp_handle: AtomicI64::new(udp_handle),
                frame_counter: AtomicI64::new(0),
                encode_avg_us: AtomicI64::new(0),
                fallback_packets: Mutex::new(VecDeque::with_capacity(8)),
            });
            let ctx_ptr = Box::into_raw(Box::new(InputCallbackContext {
                shared: Arc::clone(&shared),
                pcm_accum: [0i16; TX_FRAME_SIZE],
                pcm_pos: 0,
                udp_scratch: [0u8; 1024],
            }));

            let mut builder: *mut AAudioStreamBuilder = null_mut();
            // SAFETY: Valid output pointer to `create_builder`.
            if unsafe { (api.create_builder)(&mut builder) } != AAUDIO_OK || builder.is_null() {
                // SAFETY: `ctx_ptr` not yet passed to any stream.
                unsafe { drop(Box::from_raw(ctx_ptr)) };
                return None;
            }

            // SAFETY: Configure 48 kHz mono PCM16 low-latency input stream.
            unsafe {
                (api.set_direction)(builder, AAUDIO_DIRECTION_INPUT);
                (api.set_sample_rate)(builder, 48_000);
                (api.set_channel_count)(builder, 1);
                (api.set_format)(builder, AAUDIO_FORMAT_PCM_I16);
                (api.set_sharing_mode)(builder, AAUDIO_SHARING_MODE_SHARED);
                (api.set_performance_mode)(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
                // `setInputPreset` only exists on API 28+; API 27 already defaults to VOICE_RECOGNITION.
                if let Some(set_preset) = api.set_input_preset {
                    set_preset(builder, AAUDIO_INPUT_PRESET_VOICE_RECOGNITION);
                }
                (api.set_data_callback)(builder, input_data_callback, ctx_ptr.cast());
                (api.set_error_callback)(builder, input_error_callback, ctx_ptr.cast());
            }

            let mut stream_ptr: *mut AAudioStream = null_mut();
            // SAFETY: Open input stream and delete builder immediately.
            let open_rc = unsafe { (api.open_stream)(builder, &mut stream_ptr) };
            // SAFETY: Always delete builder.
            unsafe { (api.delete_builder)(builder) };

            if open_rc != AAUDIO_OK || stream_ptr.is_null() {
                // SAFETY: Stream was not opened; reclaim `ctx_ptr`.
                unsafe { drop(Box::from_raw(ctx_ptr)) };
                return None;
            }

            // SAFETY: `stream_ptr` is valid; set compact low-latency burst buffer.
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

        pub(crate) fn set_config(
            &self,
            transmitting: bool,
            muted: bool,
            target_id: u8,
            amplitude_boost: f32,
            udp_handle: i64,
        ) {
            self.shared.muted.store(muted, Ordering::Release);
            self.shared.target_id.store(target_id, Ordering::Relaxed);
            self.shared
                .amplitude_boost_bits
                .store(amplitude_boost.to_bits(), Ordering::Relaxed);
            self.shared.udp_handle.store(udp_handle, Ordering::Release);
            let was_tx = self
                .shared
                .transmitting
                .swap(transmitting, Ordering::AcqRel);
            if was_tx && !transmitting {
                self.flush_tail();
            }
        }

        fn flush_tail(&self) {
            let mut udp_scratch = [0u8; 1024];
            let target = self.shared.target_id.load(Ordering::Relaxed);
            let udp_handle = self.shared.udp_handle.load(Ordering::Acquire);
            if let Ok(mut pipe) = self.shared.pipeline.lock() {
                let mut fc = self.shared.frame_counter.load(Ordering::Relaxed);
                let flushed = pipe.flush_mumble_udp_packet(target, &mut fc, &mut udp_scratch);
                self.shared.frame_counter.store(fc, Ordering::Relaxed);
                if let Ok(udp_len) = flushed
                    && udp_len > 0
                {
                    if udp_handle > 0 {
                        let _ = crate::udp_engine::send_voice_packet(
                            udp_handle,
                            &udp_scratch[..udp_len],
                        );
                    } else if let Ok(mut q) = self.shared.fallback_packets.lock()
                        && q.len() < 32
                    {
                        q.push_back(udp_scratch[..udp_len].to_vec());
                    }
                }
            }
        }

        pub(crate) fn start(&self) -> bool {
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
            // SAFETY: `self.stream` is valid and guarded by `stream_op_lock`.
            let rc = unsafe { (api.request_start)(self.stream.as_ptr()) };
            if rc == AAUDIO_OK {
                self.shared.stream_active.store(true, Ordering::Release);
                true
            } else {
                false
            }
        }

        pub(crate) fn stop(&self) {
            if self.shared.transmitting.swap(false, Ordering::AcqRel) {
                self.flush_tail();
            }
            let Some(api) = aaudio_api() else {
                return;
            };
            if let Ok(_guard) = self.stream_op_lock.lock()
                && self.shared.stream_active.swap(false, Ordering::AcqRel)
            {
                // SAFETY: `self.stream` is valid and guarded by `stream_op_lock`.
                unsafe {
                    let _ = (api.request_stop)(self.stream.as_ptr());
                }
            }
        }

        pub(crate) fn poll_fallback_packet(&self) -> Option<Vec<u8>> {
            self.shared.fallback_packets.lock().ok()?.pop_front()
        }

        pub(crate) fn encode_avg_us(&self) -> i64 {
            self.shared.encode_avg_us.load(Ordering::Relaxed)
        }

        pub(crate) fn is_disconnected(&self) -> bool {
            self.shared.disconnected.load(Ordering::Acquire)
        }
    }

    impl Drop for AaudioInputEngine {
        fn drop(&mut self) {
            self.shared.running.store(false, Ordering::Release);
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
            // SAFETY: Stream is closed; `ctx_ptr` is no longer accessed by AAudio.
            unsafe {
                drop(Box::from_raw(self.ctx_ptr));
            }
        }
    }
}

#[cfg(not(target_os = "android"))]
mod host_stub {
    use crate::rx_mixer_registry::RxMixerSlot;
    use std::sync::Arc;

    pub(crate) struct AaudioOutputEngine;

    impl AaudioOutputEngine {
        pub(crate) fn create(_rx_slot: Arc<RxMixerSlot>, _usage: i32) -> Option<Self> {
            None
        }

        pub(crate) fn start(&self) -> bool {
            false
        }

        pub(crate) fn stop(&self) {}

        pub(crate) fn poll_events(
            &self,
            _timeout_ms: i64,
        ) -> (Vec<(i32, u8)>, bool, bool, [i64; 3]) {
            (Vec::new(), false, true, [0; 3])
        }
    }

    pub(crate) struct AaudioInputEngine;

    impl AaudioInputEngine {
        pub(crate) fn create(
            _sample_rate: i32,
            _frames_per_packet: usize,
            _bitrate: i32,
            _enable_rnnoise: bool,
            _udp_handle: i64,
        ) -> Option<Self> {
            None
        }

        pub(crate) fn set_config(
            &self,
            _transmitting: bool,
            _muted: bool,
            _target_id: u8,
            _amplitude_boost: f32,
            _udp_handle: i64,
        ) {
        }

        pub(crate) fn start(&self) -> bool {
            false
        }

        pub(crate) fn stop(&self) {}

        pub(crate) fn poll_fallback_packet(&self) -> Option<Vec<u8>> {
            None
        }

        pub(crate) fn encode_avg_us(&self) -> i64 {
            0
        }

        pub(crate) fn is_disconnected(&self) -> bool {
            true
        }
    }
}

#[cfg(target_os = "android")]
pub(crate) use android_impl::{AaudioInputEngine, AaudioOutputEngine};
#[cfg(not(target_os = "android"))]
pub(crate) use host_stub::{AaudioInputEngine, AaudioOutputEngine};
