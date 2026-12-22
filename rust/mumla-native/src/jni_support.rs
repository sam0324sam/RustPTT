//! Shared JNI handle table and stack-allocated scratch buffer helpers for `libmumla_native.so`.

use std::mem::MaybeUninit;
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use jni::JNIEnv;
use jni::objects::{JByteArray, JFloatArray, JIntArray, JShortArray};
use jni::sys::{jbyte, jint, jlong};

pub(crate) const STACK_BYTES_CAP: usize = 4096;
const STACK_SHORTS_CAP: usize = 2880;
const STACK_FLOATS_CAP: usize = 5760;

type Slot<T> = Arc<Mutex<T>>;
type SlotTable<T> = RwLock<Vec<Option<Slot<T>>>>;

pub(crate) struct HandleTable<T> {
    slots: OnceLock<SlotTable<T>>,
}

impl<T> HandleTable<T> {
    pub(crate) const fn new() -> Self {
        Self {
            slots: OnceLock::new(),
        }
    }

    fn table(&self) -> &SlotTable<T> {
        self.slots.get_or_init(|| RwLock::new(Vec::new()))
    }

    pub(crate) fn insert(&self, val: T) -> jlong {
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

    pub(crate) fn with<R>(&self, handle: jlong, f: impl FnOnce(&mut T) -> R) -> Option<R> {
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

    pub(crate) fn remove(&self, handle: jlong) {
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

fn clear_on_exception(env: &JNIEnv) -> Option<()> {
    if !matches!(env.exception_check(), Ok(false)) {
        let _ = env.exception_clear();
        None
    } else {
        Some(())
    }
}

pub(crate) fn read_byte_region(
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

pub(crate) fn write_byte_region(
    env: &JNIEnv,
    arr: &JByteArray,
    offset: jint,
    src: &[u8],
) -> Option<()> {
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

pub(crate) fn with_read_bytes<R>(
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

pub(crate) fn with_short_scratch<R>(len: usize, f: impl FnOnce(&mut [i16]) -> R) -> R {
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

pub(crate) fn with_float_scratch<R>(len: usize, f: impl FnOnce(&mut [f32]) -> R) -> R {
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

pub(crate) fn with_byte_scratch<R>(len: usize, f: impl FnOnce(&mut [u8]) -> R) -> R {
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

pub(crate) fn write_int_scalar(env: &JNIEnv, arr: &JIntArray, idx: jint, val: jint) {
    if !arr.is_null() && idx >= 0 && env.set_int_array_region(arr, idx, &[val]).is_err() {
        let _ = env.exception_clear();
    }
}

pub(crate) fn read_short_prefix(
    env: &JNIEnv,
    arr: &JShortArray,
    count: usize,
    dst: &mut [i16],
) -> Option<()> {
    if arr.is_null() || dst.len() < count {
        return None;
    }
    let arr_len = usize::try_from(env.get_array_length(arr).ok()?).ok()?;
    if arr_len < count {
        return None;
    }
    if env
        .get_short_array_region(arr, 0, &mut dst[..count])
        .is_err()
    {
        let _ = env.exception_clear();
        return None;
    }
    Some(())
}

pub(crate) fn write_short_prefix(env: &JNIEnv, arr: &JShortArray, src: &[i16]) -> Option<()> {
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

pub(crate) fn write_float_prefix(env: &JNIEnv, arr: &JFloatArray, src: &[f32]) -> Option<()> {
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
