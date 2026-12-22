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

/// Largest generation; it then wraps to 1, so a handle is always positive.
const MAX_GENERATION: u32 = 0x7FFF_FFFF;

struct GenSlot<V> {
    generation: u32,
    value: Option<V>,
}

/// Native objects handed to Java as `jlong` handles.
///
/// A handle is `(generation << 32) | (index + 1)`. Freeing a slot bumps its generation, so a
/// handle kept after its object was destroyed (an audio rebuild, a reconnect) no longer resolves,
/// even once the slot holds a new object. Which slot an object gets is unchanged: the first free
/// one, else a new one at the end. A poisoned lock still yields handle 0 on insert.
pub(crate) struct GenTable<V> {
    slots: OnceLock<RwLock<Vec<GenSlot<V>>>>,
}

impl<V: Clone> GenTable<V> {
    pub(crate) const fn new() -> Self {
        Self {
            slots: OnceLock::new(),
        }
    }

    fn table(&self) -> &RwLock<Vec<GenSlot<V>>> {
        self.slots.get_or_init(|| RwLock::new(Vec::new()))
    }

    fn encode(idx: usize, generation: u32) -> jlong {
        let Some(index) = idx.checked_add(1).and_then(|i| u32::try_from(i).ok()) else {
            return 0;
        };
        (jlong::from(generation) << 32) | jlong::from(index)
    }

    fn decode(handle: jlong) -> Option<(usize, u32)> {
        if handle <= 0 {
            return None;
        }
        let index = u32::try_from(handle & 0xFFFF_FFFF).ok()?;
        let generation = u32::try_from(handle >> 32).ok()?;
        if index == 0 || generation == 0 {
            return None;
        }
        Some((usize::try_from(index - 1).ok()?, generation))
    }

    pub(crate) fn insert(&self, val: V) -> jlong {
        let Ok(mut guard) = self.table().write() else {
            return 0;
        };
        for (idx, slot) in guard.iter_mut().enumerate() {
            if slot.value.is_none() {
                slot.value = Some(val);
                return Self::encode(idx, slot.generation);
            }
        }
        guard.push(GenSlot {
            generation: 1,
            value: Some(val),
        });
        Self::encode(guard.len() - 1, 1)
    }

    /// The object behind `handle`, if the handle is current.
    pub(crate) fn get(&self, handle: jlong) -> Option<V> {
        let (idx, generation) = Self::decode(handle)?;
        let guard = self.table().read().ok()?;
        let slot = guard.get(idx)?;
        if slot.generation != generation {
            return None;
        }
        slot.value.clone()
    }

    /// Runs `f` on the object behind a current `handle` while the table's read guard is held,
    /// without cloning the stored value. A concurrent `take` waits for the guard, so the caller
    /// of `with_ref` never ends up owning the value and never runs its `Drop`.
    pub(crate) fn with_ref<R>(&self, handle: jlong, f: impl FnOnce(&V) -> R) -> Option<R> {
        let (idx, generation) = Self::decode(handle)?;
        let guard = self.table().read().ok()?;
        let slot = guard.get(idx)?;
        if slot.generation != generation {
            return None;
        }
        slot.value.as_ref().map(f)
    }

    /// Frees the slot of a current `handle` and returns its object; stale handles free nothing.
    pub(crate) fn take(&self, handle: jlong) -> Option<V> {
        let (idx, generation) = Self::decode(handle)?;
        let mut guard = self.table().write().ok()?;
        let slot = guard.get_mut(idx)?;
        if slot.generation != generation {
            return None;
        }
        let value = slot.value.take()?;
        slot.generation = if slot.generation >= MAX_GENERATION {
            1
        } else {
            slot.generation + 1
        };
        Some(value)
    }
}

pub(crate) struct HandleTable<T> {
    slots: GenTable<Slot<T>>,
}

impl<T> HandleTable<T> {
    pub(crate) const fn new() -> Self {
        Self {
            slots: GenTable::new(),
        }
    }

    pub(crate) fn insert(&self, val: T) -> jlong {
        self.slots.insert(Arc::new(Mutex::new(val)))
    }

    pub(crate) fn with<R>(&self, handle: jlong, f: impl FnOnce(&mut T) -> R) -> Option<R> {
        let arc = self.slots.get(handle)?;
        let mut inner = arc.lock().ok()?;
        Some(f(&mut inner))
    }

    pub(crate) fn remove(&self, handle: jlong) {
        let _ = self.slots.take(handle);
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

#[cfg(test)]
mod tests {
    use super::{GenTable, HandleTable, MAX_GENERATION};

    #[test]
    fn handles_resolve_to_their_object() {
        let table: GenTable<u32> = GenTable::new();
        let a = table.insert(10);
        let b = table.insert(20);
        assert!(a > 0 && b > 0 && a != b);
        assert_eq!(table.get(a), Some(10));
        assert_eq!(table.get(b), Some(20));
    }

    #[test]
    fn stale_handle_is_rejected_after_the_slot_is_reused() {
        let table: GenTable<u32> = GenTable::new();
        let old = table.insert(1);
        assert_eq!(table.take(old), Some(1));
        let new = table.insert(2);
        // Same slot as before (first free one), but a new generation.
        assert_eq!(new & 0xFFFF_FFFF, old & 0xFFFF_FFFF);
        assert_ne!(new, old);
        assert_eq!(table.get(old), None);
        assert_eq!(
            table.take(old),
            None,
            "a stale handle must not free the new object"
        );
        assert_eq!(table.get(new), Some(2));
    }

    #[test]
    fn take_frees_once() {
        let table: GenTable<u32> = GenTable::new();
        let h = table.insert(7);
        assert_eq!(table.take(h), Some(7));
        assert_eq!(table.take(h), None);
        assert_eq!(table.get(h), None);
    }

    #[test]
    fn slot_choice_is_first_free_then_append() {
        let table: GenTable<u32> = GenTable::new();
        let a = table.insert(1);
        let b = table.insert(2);
        let c = table.insert(3);
        assert_eq!(
            [a & 0xFFFF_FFFF, b & 0xFFFF_FFFF, c & 0xFFFF_FFFF],
            [1, 2, 3]
        );
        let _ = table.take(b);
        let d = table.insert(4);
        assert_eq!(d & 0xFFFF_FFFF, 2);
        let e = table.insert(5);
        assert_eq!(e & 0xFFFF_FFFF, 4);
    }

    #[test]
    fn malformed_handles_are_rejected() {
        let table: GenTable<u32> = GenTable::new();
        let h = table.insert(1);
        for bad in [
            0,
            -1,
            i64::MIN,
            h & 0xFFFF_FFFF,
            h | 0xFFFF,
            (1_i64 << 32) | 99,
        ] {
            assert_eq!(table.get(bad), None, "handle {bad:#x}");
            assert_eq!(table.take(bad), None, "handle {bad:#x}");
        }
        assert_eq!(table.get(h), Some(1));
    }

    #[test]
    fn generation_wraps_to_one_and_handles_stay_positive() {
        let table: GenTable<u32> = GenTable::new();
        let first = table.insert(0);
        let _ = table.take(first);
        if let Ok(mut guard) = table.table().write() {
            guard[0].generation = MAX_GENERATION;
        }
        let top = table.insert(1);
        assert!(top > 0);
        assert_eq!(top >> 32, i64::from(MAX_GENERATION));
        assert_eq!(table.take(top), Some(1));
        let wrapped = table.insert(2);
        assert_eq!(wrapped >> 32, 1);
        assert!(wrapped > 0);
        assert_eq!(table.get(top), None);
    }

    #[test]
    fn handle_table_rejects_stale_handles() {
        let table: HandleTable<Vec<u8>> = HandleTable::new();
        let old = table.insert(vec![1]);
        table.remove(old);
        let new = table.insert(vec![2]);
        assert_eq!(table.with(old, |v| v.clone()), None);
        assert_eq!(table.with(new, |v| v.clone()), Some(vec![2]));
    }

    struct DropProbe {
        dropped_on: std::sync::Arc<std::sync::Mutex<Option<std::thread::ThreadId>>>,
    }

    impl Drop for DropProbe {
        fn drop(&mut self) {
            *self.dropped_on.lock().unwrap() = Some(std::thread::current().id());
        }
    }

    #[test]
    fn with_ref_callers_never_become_the_last_owner() {
        use std::sync::{Arc, Mutex};
        use std::time::Duration;

        let table: Arc<GenTable<Arc<DropProbe>>> = Arc::new(GenTable::new());
        let dropped_on = Arc::new(Mutex::new(None));
        let handle = table.insert(Arc::new(DropProbe {
            dropped_on: dropped_on.clone(),
        }));
        assert!(handle > 0);

        let caller = std::thread::current().id();
        let mut taker = None;
        let seen = table.with_ref(handle, |probe| {
            // No clone of the stored value is made for the caller.
            assert_eq!(Arc::strong_count(probe), 1);
            // A concurrent take (disconnect) cannot free the value while the caller uses it.
            let t = table.clone();
            taker = Some(std::thread::spawn(move || {
                let removed = t.take(handle);
                assert!(removed.is_some());
                drop(removed);
                std::thread::current().id()
            }));
            std::thread::sleep(Duration::from_millis(50));
            assert!(dropped_on.lock().unwrap().is_none());
            7
        });
        assert_eq!(seen, Some(7));
        let taker_id = taker.unwrap().join().unwrap();
        let dropped = dropped_on.lock().unwrap().expect("value dropped by take");
        assert_eq!(dropped, taker_id);
        assert_ne!(dropped, caller);
        assert_eq!(table.with_ref(handle, |_| ()), None);
    }
}
