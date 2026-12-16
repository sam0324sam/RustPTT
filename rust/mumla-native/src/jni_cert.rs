//! Compact JNI bridge exposing pure-Rust X.509 v3 and PKCS#12 operations on
//! `se.lublin.humla.net.Pkcs12CertNative` inside the unified `libmumla_native.so`.

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JIntArray, JObject, JObjectArray, JString};
use jni::sys::{jbyteArray, jint, jlong, jobjectArray};
use mumla_cert::{CertError, assemble_cert, build_tbs_cert, decode_pkcs12, encode_pkcs12};

fn read_str(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    match env.get_string(s) {
        Ok(js) => Some(js.into()),
        Err(_) => {
            let _ = env.exception_clear();
            None
        }
    }
}

fn read_bytes(env: &JNIEnv, arr: &JByteArray) -> Option<Vec<u8>> {
    if arr.is_null() {
        return None;
    }
    match env.convert_byte_array(arr) {
        Ok(v) => Some(v),
        Err(_) => {
            let _ = env.exception_clear();
            None
        }
    }
}

fn to_jbyte_array(env: &JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

fn write_status(env: &JNIEnv, out_status: &JIntArray, code: jint) {
    if !out_status.is_null() {
        let _ = env.set_int_array_region(out_status, 0, &[code]);
        let _ = env.exception_clear();
    }
}

// SAFETY: JNI entry point for `se.lublin.humla.net.Pkcs12CertNative.nativeBuildX509Tbs`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_Pkcs12CertNative_nativeBuildX509Tbs<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    common_name: JString<'local>,
    serial: jlong,
    not_before_epoch_sec: jlong,
    not_after_epoch_sec: jlong,
    spki_der: JByteArray<'local>,
) -> jbyteArray {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (Some(cn), Ok(ser), Some(spki)) = (
            read_str(&mut env, &common_name),
            u64::try_from(serial),
            read_bytes(&env, &spki_der),
        ) else {
            return std::ptr::null_mut();
        };
        match build_tbs_cert(&cn, ser, not_before_epoch_sec, not_after_epoch_sec, &spki) {
            Ok(tbs) => to_jbyte_array(&env, &tbs),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

// SAFETY: JNI entry point for `se.lublin.humla.net.Pkcs12CertNative.nativeAssembleX509Cert`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_Pkcs12CertNative_nativeAssembleX509Cert<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    tbs_der: JByteArray<'local>,
    signature: JByteArray<'local>,
) -> jbyteArray {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (Some(tbs), Some(sig)) = (read_bytes(&env, &tbs_der), read_bytes(&env, &signature))
        else {
            return std::ptr::null_mut();
        };
        match assemble_cert(&tbs, &sig) {
            Ok(cert) => to_jbyte_array(&env, &cert),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

// SAFETY: JNI entry point for `se.lublin.humla.net.Pkcs12CertNative.nativeEncodePkcs12`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_Pkcs12CertNative_nativeEncodePkcs12<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pkcs8_der: JByteArray<'local>,
    cert_chain: JObjectArray<'local>,
    friendly_name: JString<'local>,
    password: JString<'local>,
) -> jbyteArray {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(pkcs8) = read_bytes(&env, &pkcs8_der) else {
            return std::ptr::null_mut();
        };
        if cert_chain.is_null() {
            return std::ptr::null_mut();
        }
        let Ok(count) = env.get_array_length(&cert_chain) else {
            let _ = env.exception_clear();
            return std::ptr::null_mut();
        };
        let mut chain_owned = Vec::with_capacity(usize::try_from(count).unwrap_or(0));
        for i in 0..count {
            let Ok(elem) = env.get_object_array_element(&cert_chain, i) else {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            };
            let arr = JByteArray::from(elem);
            let Some(bytes) = read_bytes(&env, &arr) else {
                return std::ptr::null_mut();
            };
            chain_owned.push(bytes);
        }
        let chain_refs: Vec<&[u8]> = chain_owned.iter().map(Vec::as_slice).collect();
        let name = read_str(&mut env, &friendly_name).unwrap_or_default();
        let pw = read_str(&mut env, &password).unwrap_or_default();
        match encode_pkcs12(&pkcs8, &chain_refs, &name, &pw) {
            Ok(p12) => to_jbyte_array(&env, &p12),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

// SAFETY: JNI entry point for `se.lublin.humla.net.Pkcs12CertNative.nativeDecodePkcs12`; nothing else defines it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_se_lublin_humla_net_Pkcs12CertNative_nativeDecodePkcs12<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    p12_bytes: JByteArray<'local>,
    password: JString<'local>,
    out_status: JIntArray<'local>,
) -> jobjectArray {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        write_status(&env, &out_status, 2);
        let Some(p12) = read_bytes(&env, &p12_bytes) else {
            return std::ptr::null_mut();
        };
        let pw = read_str(&mut env, &password).unwrap_or_default();
        let decoded = match decode_pkcs12(&p12, &pw) {
            Ok(d) => d,
            Err(CertError::WrongPassword) => {
                write_status(&env, &out_status, 1);
                return std::ptr::null_mut();
            }
            Err(CertError::UnsupportedAlgorithm(_)) => {
                write_status(&env, &out_status, 3);
                return std::ptr::null_mut();
            }
            Err(CertError::InvalidFormat(_)) => return std::ptr::null_mut(),
        };
        let Ok(total_len) = jint::try_from(2 + decoded.cert_chain.len()) else {
            return std::ptr::null_mut();
        };
        let Ok(out_arr) = env.new_object_array(total_len, "java/lang/Object", JObject::null())
        else {
            let _ = env.exception_clear();
            return std::ptr::null_mut();
        };
        let Ok(alg_str) = env.new_string(decoded.key_algorithm) else {
            let _ = env.exception_clear();
            return std::ptr::null_mut();
        };
        let Ok(key_arr) = env.byte_array_from_slice(&decoded.private_key_pkcs8) else {
            let _ = env.exception_clear();
            return std::ptr::null_mut();
        };
        if env.set_object_array_element(&out_arr, 0, &alg_str).is_err()
            || env.set_object_array_element(&out_arr, 1, &key_arr).is_err()
        {
            let _ = env.exception_clear();
            return std::ptr::null_mut();
        }
        for (i, cert) in decoded.cert_chain.iter().enumerate() {
            let Ok(cert_arr) = env.byte_array_from_slice(cert) else {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            };
            let idx = jint::try_from(i + 2).unwrap_or(2);
            if env
                .set_object_array_element(&out_arr, idx, &cert_arr)
                .is_err()
            {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        }
        write_status(&env, &out_status, 0);
        out_arr.into_raw()
    }))
    .unwrap_or(std::ptr::null_mut())
}
