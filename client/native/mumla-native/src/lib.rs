//! Unified production JNI entry points for Mumla (`libmumla_native.so`).

pub mod aaudio_engine;
pub mod hardware_led;
mod java_abi;
pub mod jni_audio;
pub mod jni_realtime;
pub mod jni_support;
mod jni_udp;
mod rx_mixer_registry;
pub mod udp_engine;

// Re-export the OCB-AES128 fast-JNI entry points from `ocb_aes128_rs` so a single shared library
// exports `OcbAes128Native` next to `NativeAudio` without duplicating symbols.
pub use ocb_aes128_rs::jni_fast::{
    Java_se_lublin_humla_net_OcbAes128Native_nativeCreate,
    Java_se_lublin_humla_net_OcbAes128Native_nativeDestroy,
    Java_se_lublin_humla_net_OcbAes128Native_nativeOcbDecrypt,
    Java_se_lublin_humla_net_OcbAes128Native_nativeOcbEncrypt,
};
