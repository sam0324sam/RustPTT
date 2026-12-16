//! The Rust port of `src/main/java/se/lublin/humla/net/OcbAes128Core.java`.
//!
//! Delegates to `crate::ocb::OcbAes128Cipher` while preserving exact `IllegalArgumentException`
//! validation and unsigned byte (`0..=255`) semantics.

#![forbid(unsafe_code)]

use crate::ocb::{AES_BLOCK_SIZE, OcbAes128Cipher};

fn parse_fixed_bytes(src: &[i64], name: &str) -> Result<[u8; AES_BLOCK_SIZE], String> {
    if src.len() != AES_BLOCK_SIZE {
        return Err(format!(
            "IllegalArgumentException: {name} length must be {AES_BLOCK_SIZE}, got {}",
            src.len()
        ));
    }
    let mut out = [0u8; AES_BLOCK_SIZE];
    for (i, &v) in src.iter().enumerate() {
        if !(0..=255).contains(&v) {
            return Err(format!(
                "IllegalArgumentException: {name}[{i}] out of byte range 0..255: {v}"
            ));
        }
        out[i] = v as u8;
    }
    Ok(out)
}

fn parse_bytes(src: &[i64], name: &str) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity(src.len());
    for (i, &v) in src.iter().enumerate() {
        if !(0..=255).contains(&v) {
            return Err(format!(
                "IllegalArgumentException: {name}[{i}] out of byte range 0..255: {v}"
            ));
        }
        out.push(v as u8);
    }
    Ok(out)
}

fn concat_to_i64(body: &[u8], tag: &[u8; AES_BLOCK_SIZE]) -> Vec<i64> {
    let mut out = Vec::with_capacity(body.len() + AES_BLOCK_SIZE);
    for &b in body {
        out.push(i64::from(b));
    }
    for &b in tag {
        out.push(i64::from(b));
    }
    out
}

/// Port of `ocbEncrypt` (`src/main/java/se/lublin/humla/net/OcbAes128Core.java`).
pub fn ocb_encrypt(key: Vec<i64>, nonce: Vec<i64>, plain: Vec<i64>) -> Result<Vec<i64>, String> {
    let key_bytes = parse_fixed_bytes(&key, "key")?;
    let nonce_bytes = parse_fixed_bytes(&nonce, "nonce")?;
    let plain_bytes = parse_bytes(&plain, "plain")?;

    let cipher = OcbAes128Cipher::new(&key_bytes);
    let mut encrypted = vec![0u8; plain_bytes.len()];
    let mut tag = [0u8; AES_BLOCK_SIZE];
    cipher
        .encrypt_into(&nonce_bytes, &plain_bytes, &mut encrypted, &mut tag)
        .map_err(|e| format!("IllegalStateException: {e}"))?;

    Ok(concat_to_i64(&encrypted, &tag))
}

/// Port of `ocbDecrypt` (`src/main/java/se/lublin/humla/net/OcbAes128Core.java`).
pub fn ocb_decrypt(
    key: Vec<i64>,
    nonce: Vec<i64>,
    ciphertext: Vec<i64>,
) -> Result<Vec<i64>, String> {
    let key_bytes = parse_fixed_bytes(&key, "key")?;
    let nonce_bytes = parse_fixed_bytes(&nonce, "nonce")?;
    let cipher_bytes = parse_bytes(&ciphertext, "ciphertext")?;

    let cipher = OcbAes128Cipher::new(&key_bytes);
    let mut plain = vec![0u8; cipher_bytes.len()];
    let mut tag = [0u8; AES_BLOCK_SIZE];
    cipher
        .decrypt_into(&nonce_bytes, &cipher_bytes, &mut plain, &mut tag)
        .map_err(|e| format!("IllegalStateException: {e}"))?;

    Ok(concat_to_i64(&plain, &tag))
}
