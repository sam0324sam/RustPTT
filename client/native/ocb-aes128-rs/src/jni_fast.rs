//! Zero-heap-allocation fast-path JNI bindings for `se.lublin.humla.net.OcbAes128Native`.
//!
//! Caches expanded AES-128 key schedules behind opaque `jlong` handles so per-packet voice
//! encryption and decryption perform zero key-expansion, zero stack zero-fill, and zero Rust
//! heap allocations for packets up to `STACK_BUF_CAP` bytes.

use std::mem::MaybeUninit;
use std::sync::{OnceLock, RwLock};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jbyte, jint, jlong};

use crate::ocb::{AES_BLOCK_SIZE, OcbAes128Cipher};

const STACK_BUF_CAP: usize = 1536;

static CIPHERS: OnceLock<RwLock<Vec<Option<OcbAes128Cipher>>>> = OnceLock::new();

fn table() -> &'static RwLock<Vec<Option<OcbAes128Cipher>>> {
    CIPHERS.get_or_init(|| RwLock::new(Vec::new()))
}

fn create_handle(key: &[u8; AES_BLOCK_SIZE]) -> jlong {
    let cipher = OcbAes128Cipher::new(key);
    let Ok(mut guard) = table().write() else {
        return 0;
    };
    for (idx, slot) in guard.iter_mut().enumerate() {
        if slot.is_none() {
            *slot = Some(cipher);
            return jlong::try_from(idx + 1).unwrap_or(0);
        }
    }
    guard.push(Some(cipher));
    jlong::try_from(guard.len()).unwrap_or(0)
}

fn destroy_handle(handle: jlong) {
    if handle <= 0 {
        return;
    }
    let Ok(idx) = usize::try_from(handle - 1) else {
        return;
    };
    let Ok(mut guard) = table().write() else {
        return;
    };
    if let Some(slot) = guard.get_mut(idx) {
        *slot = None;
    }
}

fn read_region_uninit(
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
    // SAFETY: `raw` is this thread's live JNIEnv pointer provided for this native call.
    let get_fn = unsafe { (**raw).GetByteArrayRegion }?;
    // SAFETY: `arr` is non-null, `offset >= 0`, `len >= 0`, and `dst` is writable for `len` bytes.
    unsafe { get_fn(raw, arr.as_raw(), offset, len, dst.cast::<jbyte>()) };
    if !matches!(env.exception_check(), Ok(false)) {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

fn write_region_raw(env: &JNIEnv, arr: &JByteArray, offset: jint, src: &[u8]) -> Option<()> {
    if arr.is_null() || offset < 0 {
        return None;
    }
    let len = jint::try_from(src.len()).ok()?;
    let raw = env.get_raw();
    // SAFETY: `raw` is this thread's live JNIEnv pointer provided for this native call.
    let set_fn = unsafe { (**raw).SetByteArrayRegion }?;
    // SAFETY: `arr` is non-null, `offset >= 0`, and `src` stays valid for `len` bytes during the call.
    unsafe { set_fn(raw, arr.as_raw(), offset, len, src.as_ptr().cast::<jbyte>()) };
    if !matches!(env.exception_check(), Ok(false)) {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

struct OcbArgs<'a> {
    encrypt: bool,
    handle: jlong,
    nonce: &'a JByteArray<'a>,
    src: &'a JByteArray<'a>,
    src_offset: jint,
    len: jint,
    dst: &'a JByteArray<'a>,
    dst_offset: jint,
    out_tag: &'a JByteArray<'a>,
}

fn run_ocb(env: &JNIEnv, args: OcbArgs<'_>) -> Option<()> {
    if args.handle <= 0
        || args.len < 0
        || args.src_offset < 0
        || args.dst_offset < 0
        || args.nonce.is_null()
        || args.src.is_null()
        || args.dst.is_null()
        || args.out_tag.is_null()
    {
        return None;
    }
    let idx = usize::try_from(args.handle - 1).ok()?;
    let n = usize::try_from(args.len).ok()?;

    let nonce_len = jint::try_from(AES_BLOCK_SIZE).ok()?;
    let mut nonce_bytes = [0u8; AES_BLOCK_SIZE];
    read_region_uninit(env, args.nonce, 0, nonce_len, nonce_bytes.as_mut_ptr())?;

    let mut stack = [MaybeUninit::<u8>::uninit(); STACK_BUF_CAP];
    let mut heap = Vec::new();
    let buf: &mut [u8] = if n <= STACK_BUF_CAP {
        let ptr = stack.as_mut_ptr().cast::<u8>();
        read_region_uninit(env, args.src, args.src_offset, args.len, ptr)?;
        // SAFETY: `read_region_uninit` initialized `n` bytes (`n <= STACK_BUF_CAP`) starting at `ptr`.
        unsafe { std::slice::from_raw_parts_mut(ptr, n) }
    } else {
        heap.resize(n, 0);
        read_region_uninit(env, args.src, args.src_offset, args.len, heap.as_mut_ptr())?;
        &mut heap[..n]
    };

    let mut tag = [0u8; AES_BLOCK_SIZE];
    {
        let guard = table().read().ok()?;
        let cipher = guard.get(idx)?.as_ref()?;
        if args.encrypt {
            cipher.encrypt_in_place(&nonce_bytes, buf, &mut tag);
        } else {
            cipher.decrypt_in_place(&nonce_bytes, buf, &mut tag);
        }
    }

    write_region_raw(env, args.dst, args.dst_offset, buf)?;
    write_region_raw(env, args.out_tag, 0, &tag)?;
    Some(())
}

// SAFETY: JNI entry point for `se.lublin.humla.net.OcbAes128Native.nativeCreate(byte[])`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_OcbAes128Native_nativeCreate<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    key: JByteArray<'local>,
) -> jlong {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(key_len) = jint::try_from(AES_BLOCK_SIZE) else {
            return 0;
        };
        let mut key_bytes = [0u8; AES_BLOCK_SIZE];
        if read_region_uninit(&env, &key, 0, key_len, key_bytes.as_mut_ptr()).is_none() {
            return 0;
        }
        create_handle(&key_bytes)
    }))
    .unwrap_or(0)
}

// SAFETY: JNI entry point for `se.lublin.humla.net.OcbAes128Native.nativeDestroy(long)`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_OcbAes128Native_nativeDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        destroy_handle(handle);
    }));
}

#[allow(clippy::too_many_arguments)]
// SAFETY: JNI entry point for `se.lublin.humla.net.OcbAes128Native.nativeOcbEncrypt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_OcbAes128Native_nativeOcbEncrypt<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    nonce: JByteArray<'local>,
    plain: JByteArray<'local>,
    plain_len: jint,
    out_encrypted: JByteArray<'local>,
    out_offset: jint,
    out_tag: JByteArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let ok = run_ocb(
            &env,
            OcbArgs {
                encrypt: true,
                handle,
                nonce: &nonce,
                src: &plain,
                src_offset: 0,
                len: plain_len,
                dst: &out_encrypted,
                dst_offset: out_offset,
                out_tag: &out_tag,
            },
        )
        .is_some();
        if ok { JNI_TRUE } else { JNI_FALSE }
    }))
    .unwrap_or(JNI_FALSE)
}

#[allow(clippy::too_many_arguments)]
// SAFETY: JNI entry point for `se.lublin.humla.net.OcbAes128Native.nativeOcbDecrypt`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_OcbAes128Native_nativeOcbDecrypt<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    nonce: JByteArray<'local>,
    encrypted: JByteArray<'local>,
    src_offset: jint,
    plain_len: jint,
    out_plain: JByteArray<'local>,
    out_tag: JByteArray<'local>,
) -> jboolean {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let ok = run_ocb(
            &env,
            OcbArgs {
                encrypt: false,
                handle,
                nonce: &nonce,
                src: &encrypted,
                src_offset,
                len: plain_len,
                dst: &out_plain,
                dst_offset: 0,
                out_tag: &out_tag,
            },
        )
        .is_some();
        if ok { JNI_TRUE } else { JNI_FALSE }
    }))
    .unwrap_or(JNI_FALSE)
}
