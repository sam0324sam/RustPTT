//! OCB-AES128 for Mumla's voice crypto: the cipher (`ocb`) and the JNI entry points that
//! HumlaUDP / CryptState call (`jni_fast`, re-exported by `mumla-native`).

#[cfg(feature = "jni")]
pub mod jni_fast;
pub mod ocb;

/// rusty_alloc: faster than the system allocator per call, and batches on all cores do
/// not serialize on it.
#[cfg(feature = "global-allocator")]
#[global_allocator]
static GLOBAL: rusty_alloc_api::RustyAlloc = rusty_alloc_api::RustyAlloc;
