//! JNI for the connection core (`rustptt_link`): `se.lublin.humla.net.LinkNative`,
//! `ProbeNative`, and the `LinkCallbacks` host. The contract is in
//! `docs/superpowers/specs/2026-12-22-rust-link-design.md`; `java_abi` checks it against the
//! Java sources.
//!
//! Callbacks run on the link's own threads, attached to the JVM once as daemons. Each call runs
//! in its own local frame, so the long-lived threads never pile up local references.

use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use jni::objects::{
    GlobalRef, JByteArray, JClass, JLongArray, JMethodID, JObject, JString, JValue,
};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jvalue};
use jni::{JNIEnv, JavaVM};

use rustptt_link::{Event, Host, Link, LinkConfig, Metrics, Probe, UdpEngine, VoiceSink};

use crate::jni_support::{GenTable, with_read_bytes};
use crate::{rx_mixer_registry, udp_engine};

/// `LinkNative.METRICS_LEN` and the index order of `LinkNative.metrics`.
pub(crate) const METRICS_LEN: usize = 15;

fn to_jboolean(b: bool) -> jboolean {
    if b { JNI_TRUE } else { JNI_FALSE }
}

// ---------------------------------------------------------------------------------------------
// Host: LinkCallbacks
// ---------------------------------------------------------------------------------------------

struct Methods {
    on_connected: JMethodID,
    on_synchronized: JMethodID,
    on_message: JMethodID,
    on_next_heartbeat: JMethodID,
    on_warning: JMethodID,
    on_log: JMethodID,
    on_disconnected: JMethodID,
    ping_extras: JMethodID,
    is_voice_active: JMethodID,
}

struct JavaHost {
    vm: JavaVM,
    callbacks: GlobalRef,
    m: Methods,
}

impl JavaHost {
    fn new(env: &mut JNIEnv, callbacks: &JObject) -> jni::errors::Result<Self> {
        let class = env.get_object_class(callbacks)?;
        let mut id = |name: &str, sig: &str| env.get_method_id(&class, name, sig);
        let m = Methods {
            on_connected: id("onConnected", "()V")?,
            on_synchronized: id("onSynchronized", "(II)V")?,
            on_message: id("onMessage", "(I[B)V")?,
            on_next_heartbeat: id("onNextHeartbeat", "(JI)V")?,
            on_warning: id("onWarning", "(Ljava/lang/String;)V")?,
            on_log: id("onLog", "(ZLjava/lang/String;)V")?,
            on_disconnected: id("onDisconnected", "(Ljava/lang/String;Ljava/lang/String;)V")?,
            ping_extras: id("pingExtras", "()[B")?,
            is_voice_active: id("isVoiceActive", "()Z")?,
        };
        Ok(Self {
            vm: env.get_java_vm()?,
            callbacks: env.new_global_ref(callbacks)?,
            m,
        })
    }

    /// Runs `f` on this thread's JNIEnv (attaching it as a daemon once) in a fresh local
    /// frame; a Java exception is logged and cleared.
    fn with_env<R: Default>(
        &self,
        f: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<R>,
    ) -> R {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return R::default();
        };
        let cb = self.callbacks.as_obj();
        let r = env.with_local_frame(8, |env| f(env, cb));
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
        r.unwrap_or_default()
    }

    fn call_void(
        &self,
        mid: JMethodID,
        args: impl FnOnce(&mut JNIEnv) -> jni::errors::Result<Vec<jvalue>>,
    ) {
        self.with_env(|env, cb| {
            let a = args(env)?;
            // SAFETY: `mid` was looked up on the callbacks object's class with a void signature
            // matching `a`.
            unsafe {
                env.call_method_unchecked(cb, mid, ReturnType::Primitive(Primitive::Void), &a)
            }?;
            Ok(())
        });
    }

    fn string(env: &mut JNIEnv, s: &str) -> jni::errors::Result<jvalue> {
        Ok(JValue::Object(&env.new_string(s)?.into()).as_jni())
    }
}

impl Host for JavaHost {
    fn on_event(&self, ev: Event<'_>) {
        let m = &self.m;
        match ev {
            Event::Connected => self.call_void(m.on_connected, |_| Ok(vec![])),
            Event::Synchronized {
                session,
                max_bandwidth,
            } => self.call_void(m.on_synchronized, |_| {
                Ok(vec![
                    JValue::Int(session as i32).as_jni(),
                    JValue::Int(max_bandwidth).as_jni(),
                ])
            }),
            Event::Message { msg_type, body } => self.call_void(m.on_message, |env| {
                let arr = env.byte_array_from_slice(body)?;
                Ok(vec![
                    JValue::Int(i32::from(msg_type)).as_jni(),
                    JValue::Object(&arr.into()).as_jni(),
                ])
            }),
            Event::NextHeartbeat {
                delay_ms,
                interval_s,
            } => self.call_void(m.on_next_heartbeat, |_| {
                Ok(vec![
                    JValue::Long(i64::try_from(delay_ms).unwrap_or(i64::MAX)).as_jni(),
                    JValue::Int(i32::try_from(interval_s).unwrap_or(i32::MAX)).as_jni(),
                ])
            }),
            Event::Warning(text) => {
                self.call_void(m.on_warning, |env| Ok(vec![Self::string(env, text)?]))
            }
            Event::Log { keepalive, line } => self.call_void(m.on_log, |env| {
                Ok(vec![
                    JValue::Bool(to_jboolean(keepalive)).as_jni(),
                    Self::string(env, line)?,
                ])
            }),
            Event::Disconnected { reason, message } => self.call_void(m.on_disconnected, |env| {
                Ok(vec![
                    Self::string(env, reason.as_str())?,
                    Self::string(env, message)?,
                ])
            }),
        }
    }

    fn ping_extras(&self) -> Vec<u8> {
        self.with_env(|env, cb| {
            // SAFETY: `pingExtras` was looked up with signature `()[B`.
            let v = unsafe {
                env.call_method_unchecked(cb, self.m.ping_extras, ReturnType::Array, &[])
            }?
            .l()?;
            if v.is_null() {
                return Ok(Vec::new());
            }
            env.convert_byte_array(JByteArray::from(v))
        })
    }

    fn voice_active(&self) -> bool {
        self.with_env(|env, cb| {
            // SAFETY: `isVoiceActive` was looked up with signature `()Z`.
            unsafe {
                env.call_method_unchecked(
                    cb,
                    self.m.is_voice_active,
                    ReturnType::Primitive(Primitive::Boolean),
                    &[],
                )
            }?
            .z()
        })
    }
}

/// Received voice goes to the native RX mixer.
struct MixerSink(i64);

impl VoiceSink for MixerSink {
    fn push_voice(&self, packet: &[u8]) {
        rx_mixer_registry::push_relayed(self.0, packet);
    }
}

// ---------------------------------------------------------------------------------------------
// LinkNative
// ---------------------------------------------------------------------------------------------

struct LinkEntry {
    link: Link,
    udp: Mutex<UdpReg>,
}

/// The link's UDP engine as registered in `udp_engine`.
#[derive(Default)]
struct UdpReg {
    /// (engine address, handle).
    current: Option<(usize, i64)>,
    /// Set by disconnect: an audio thread racing it must not register the engine again (that
    /// registration would never be removed).
    closed: bool,
}

impl LinkEntry {
    fn udp_handle(&self, engine: &Arc<UdpEngine>) -> i64 {
        let key = Arc::as_ptr(engine) as usize;
        let mut reg = self.udp.lock().unwrap_or_else(PoisonError::into_inner);
        if reg.closed {
            return 0;
        }
        match reg.current {
            Some((k, h)) if k == key => h,
            old => {
                if let Some((_, h)) = old {
                    udp_engine::unregister(h);
                }
                let h = udp_engine::register(engine.clone());
                reg.current = Some((key, h));
                h
            }
        }
    }

    fn unregister_udp(&self) {
        let mut reg = self.udp.lock().unwrap_or_else(PoisonError::into_inner);
        reg.closed = true;
        if let Some((_, h)) = reg.current.take() {
            udp_engine::unregister(h);
        }
    }
}

static LINKS: GenTable<Arc<LinkEntry>> = GenTable::new();

fn with_link<R>(handle: jlong, default: R, f: impl FnOnce(&LinkEntry) -> R) -> R {
    match LINKS.get(handle) {
        Some(e) => f(&e),
        None => default,
    }
}

/// Runs a JNI body, turning a panic into `default`.
fn guarded<R>(default: R, f: impl FnOnce() -> R) -> R {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or_else(|p| {
        let what = p
            .downcast_ref::<&str>()
            .map(|s| (*s).to_owned())
            .or_else(|| p.downcast_ref::<String>().cloned())
            .unwrap_or_default();
        log_error(&format!("panic in a LinkNative call: {what}"));
        default
    })
}

/// One line to Android logcat (tag `RustpttLink`); stderr on host builds.
fn log_error(msg: &str) {
    #[cfg(target_os = "android")]
    {
        #[link(name = "log")]
        unsafe extern "C" {
            fn __android_log_write(
                prio: std::ffi::c_int,
                tag: *const std::ffi::c_char,
                text: *const std::ffi::c_char,
            ) -> std::ffi::c_int;
        }
        if let Ok(text) = std::ffi::CString::new(msg) {
            // SAFETY: both pointers are valid NUL-terminated strings for the duration of the call.
            unsafe {
                __android_log_write(6, c"RustpttLink".as_ptr(), text.as_ptr());
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    eprintln!("RustpttLink: {msg}");
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.connect`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_connect<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    force_tcp: jboolean,
    ping_interval_s: jint,
    tcp_standby: jboolean,
    callbacks: JObject<'local>,
) -> jlong {
    guarded(0, || {
        if host.is_null() || callbacks.is_null() {
            return 0;
        }
        let Ok(host) = env.get_string(&host).map(String::from) else {
            return 0;
        };
        let (Ok(port), Ok(interval)) = (u16::try_from(port), u32::try_from(ping_interval_s)) else {
            log_error(&format!(
                "connect: bad port {port} or ping interval {ping_interval_s}"
            ));
            return 0;
        };
        let app = match JavaHost::new(&mut env, &callbacks) {
            Ok(app) => app,
            Err(e) => {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
                log_error(&format!("connect: callbacks lookup failed: {e}"));
                return 0;
            }
        };
        let cfg = LinkConfig {
            host,
            port,
            force_tcp: force_tcp != JNI_FALSE,
            ping_interval_s: interval,
            tcp_standby: tcp_standby != JNI_FALSE,
        };
        let link = Link::connect(cfg, Arc::new(app), None);
        LINKS.insert(Arc::new(LinkEntry {
            link,
            udp: Mutex::new(UdpReg::default()),
        }))
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.setRxMixer`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_setRxMixer<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    rx_mixer: jlong,
) {
    guarded((), || {
        with_link(link, (), |e| {
            let sink: Option<Arc<dyn VoiceSink>> = if rx_mixer > 0 {
                Some(Arc::new(MixerSink(rx_mixer)))
            } else {
                None
            };
            e.link.set_voice_sink(sink);
        });
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.send`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_send<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    msg_type: jint,
    body: JByteArray<'local>,
    length: jint,
) {
    guarded((), || {
        let Ok(ty) = u16::try_from(msg_type) else {
            return;
        };
        with_link(link, (), |e| {
            let _ = with_read_bytes(&env, &body, 0, length, |b| e.link.send(ty, b));
        });
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.sendVoice`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_sendVoice<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    packet: JByteArray<'local>,
    length: jint,
) {
    guarded((), || {
        with_link(link, (), |e| {
            let _ = with_read_bytes(&env, &packet, 0, length, |b| e.link.send_voice(b));
        });
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.sendFloorDatagram`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_sendFloorDatagram<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    body: JByteArray<'local>,
    length: jint,
) -> jboolean {
    guarded(JNI_FALSE, || {
        with_link(link, JNI_FALSE, |e| {
            let sent = with_read_bytes(&env, &body, 0, length, |b| e.link.send_floor_datagram(b));
            to_jboolean(sent.unwrap_or(false))
        })
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.activeUdpHandle`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_activeUdpHandle<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) -> jlong {
    guarded(0, || {
        with_link(link, 0, |e| match e.link.active_udp() {
            Some(engine) => e.udp_handle(&engine),
            None => 0,
        })
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.setPingInterval`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_setPingInterval<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    seconds: jint,
) {
    guarded((), || {
        with_link(link, (), |e| {
            e.link
                .set_ping_interval(u32::try_from(seconds).unwrap_or(0))
        })
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.setTcpStandby`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_setTcpStandby<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    on: jboolean,
) {
    guarded((), || {
        with_link(link, (), |e| e.link.set_tcp_standby(on != JNI_FALSE))
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.onVoiceActivity`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_onVoiceActivity<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    local_tx: jboolean,
) {
    guarded((), || {
        with_link(link, (), |e| {
            e.link.on_voice_activity(local_tx != JNI_FALSE)
        })
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.onTxPress`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_onTxPress<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || with_link(link, (), |e| e.link.on_tx_press()));
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.onTxTalk`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_onTxTalk<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    talking: jboolean,
) {
    guarded((), || {
        with_link(link, (), |e| e.link.on_tx_talk(talking != JNI_FALSE))
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.onRemoteFloorTaken`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_onRemoteFloorTaken<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || {
        with_link(link, (), |e| e.link.on_remote_floor_taken())
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.onRemoteTalkState`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_onRemoteTalkState<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    session: jint,
    talking: jboolean,
) {
    guarded((), || {
        with_link(link, (), |e| {
            e.link
                .on_remote_talk_state(session as u32, talking != JNI_FALSE)
        })
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.pingNow`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_pingNow<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || with_link(link, (), |e| e.link.ping_now()));
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.probeNetwork`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_probeNetwork<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || with_link(link, (), |e| e.link.probe_network()));
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.checkLink`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_checkLink<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || with_link(link, (), |e| e.link.check_link()));
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.pingAndAwaitPongMs`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_pingAndAwaitPongMs<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    timeout_ms: jlong,
) -> jlong {
    guarded(-1, || {
        let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
        with_link(link, -1, |e| match e.link.ping_and_await_pong(timeout) {
            Some(d) => i64::try_from(d.as_millis()).unwrap_or(i64::MAX),
            None => -1,
        })
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.isUsingUdp`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_isUsingUdp<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) -> jboolean {
    guarded(JNI_FALSE, || {
        with_link(link, JNI_FALSE, |e| to_jboolean(e.link.is_using_udp()))
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.isTcpStandby`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_isTcpStandby<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) -> jboolean {
    guarded(JNI_FALSE, || {
        with_link(link, JNI_FALSE, |e| to_jboolean(e.link.is_tcp_standby()))
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.pingIntervalS`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_pingIntervalS<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) -> jint {
    guarded(0, || {
        with_link(link, 0, |e| {
            i32::try_from(e.link.ping_interval_s()).unwrap_or(i32::MAX)
        })
    })
}

/// The `LinkNative.M_*` order.
pub(crate) fn metrics_array(m: &Metrics) -> [i64; METRICS_LEN] {
    let l = |v: u64| i64::try_from(v).unwrap_or(i64::MAX);
    [
        l(m.tcp_rtt_us),
        l(m.tcp_rtt_avg_us),
        l(m.udp_rtt_us),
        l(m.udp_rtt_avg_us),
        i64::from(m.using_udp),
        l(m.udp_fallbacks),
        l(m.ping_timeouts),
        l(m.good),
        l(m.late),
        l(m.lost),
        l(m.resync),
        l(m.rx_decrypt_errors),
        l(m.remote_good),
        l(m.remote_late),
        l(m.remote_lost),
    ]
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.metrics`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_metrics<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
    out: JLongArray<'local>,
) {
    guarded((), || {
        if out.is_null() {
            return;
        }
        let values = with_link(link, [0; METRICS_LEN], |e| metrics_array(&e.link.metrics()));
        let len = env.get_array_length(&out).unwrap_or(0);
        let n = usize::try_from(len).unwrap_or(0).min(METRICS_LEN);
        if env.set_long_array_region(&out, 0, &values[..n]).is_err() {
            let _ = env.exception_clear();
        }
    });
}

// SAFETY: JNI entry point for `se.lublin.humla.net.LinkNative.disconnect`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_LinkNative_disconnect<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    link: jlong,
) {
    guarded((), || {
        if let Some(e) = LINKS.take(link) {
            e.link.disconnect();
            e.unregister_udp();
        }
    });
}

// ---------------------------------------------------------------------------------------------
// ProbeNative
// ---------------------------------------------------------------------------------------------

static PROBES: GenTable<Arc<Mutex<Probe>>> = GenTable::new();

fn duration_ms(ms: jint) -> Duration {
    Duration::from_millis(u64::try_from(ms).unwrap_or(0).max(1))
}

// SAFETY: JNI entry point for `se.lublin.humla.net.ProbeNative.open`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_ProbeNative_open<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    timeout_ms: jint,
) -> jlong {
    guarded(-1, || {
        if host.is_null() {
            return -1;
        }
        let Ok(host) = env.get_string(&host).map(String::from) else {
            return -1;
        };
        let Ok(port) = u16::try_from(port) else {
            return -1;
        };
        match Probe::open(&host, port, duration_ms(timeout_ms)) {
            Ok(Some(p)) => PROBES.insert(Arc::new(Mutex::new(p))),
            Ok(None) => 0,
            Err(_) => -1,
        }
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.ProbeNative.serverTimeoutS`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_ProbeNative_serverTimeoutS<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    probe: jlong,
) -> jint {
    guarded(0, || {
        PROBES.get(probe).map_or(0, |p| {
            let t = p
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .server_timeout_s();
            i32::try_from(t).unwrap_or(i32::MAX)
        })
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.ProbeNative.ping`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_ProbeNative_ping<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    probe: jlong,
    timeout_ms: jint,
) -> jlong {
    guarded(-1, || {
        let Some(p) = PROBES.get(probe) else {
            return -1;
        };
        let mut p = p.lock().unwrap_or_else(PoisonError::into_inner);
        match p.ping(duration_ms(timeout_ms)) {
            Ok(d) => i64::try_from(d.as_millis()).unwrap_or(i64::MAX),
            Err(_) => -1,
        }
    })
}

// SAFETY: JNI entry point for `se.lublin.humla.net.ProbeNative.close`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_ProbeNative_close<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    probe: jlong,
) {
    guarded((), || {
        if let Some(p) = PROBES.take(probe) {
            p.lock().unwrap_or_else(PoisonError::into_inner).close();
        }
    });
}
