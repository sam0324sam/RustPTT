//! Pure safe Rust RFC 7292 PKCS#12 decoder and encoder (supporting legacy BER/3DES/RC2,
//! unencrypted KeyBag, and modern PBES2/PBKDF2-HMAC-SHA256/AES-256-CBC).

use aes::{Aes128, Aes192, Aes256};
use cbc::cipher::{
    BlockDecryptMut, BlockEncryptMut, InnerIvInit, KeyInit, KeyIvInit, block_padding::Pkcs7,
};
use des::{TdesEde2, TdesEde3};
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use rc2::Rc2;
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha384, Sha512};

use crate::asn1::{
    TAG_CONTEXT_CONSTRUCTED_0, TAG_CONTEXT_PRIMITIVE_0, TAG_INTEGER, TAG_OCTET_STRING,
    TAG_SEQUENCE, TAG_SET, Tlv, bmp_string, context_explicit, encode_oid, integer_u64, null,
    octet_string, sequence, set, wrap_tlv,
};
use crate::error::CertError;

const MAX_ITERATIONS: u64 = 2_000_000;
const ENCODE_ITERATIONS: u64 = 2_048;

const OID_PKCS7_DATA: &[u32] = &[1, 2, 840, 113_549, 1, 7, 1];
const OID_PKCS7_ENCRYPTED_DATA: &[u32] = &[1, 2, 840, 113_549, 1, 7, 6];

const OID_PBE_SHA_3KEY_TDES: &[u32] = &[1, 2, 840, 113_549, 1, 12, 1, 3];
const OID_PBE_SHA_2KEY_TDES: &[u32] = &[1, 2, 840, 113_549, 1, 12, 1, 4];
const OID_PBE_SHA_128_RC2: &[u32] = &[1, 2, 840, 113_549, 1, 12, 1, 5];
const OID_PBE_SHA_40_RC2: &[u32] = &[1, 2, 840, 113_549, 1, 12, 1, 6];

const OID_PBKDF2: &[u32] = &[1, 2, 840, 113_549, 1, 5, 12];
const OID_PBES2: &[u32] = &[1, 2, 840, 113_549, 1, 5, 13];

const OID_SHA1: &[u32] = &[1, 3, 14, 3, 2, 26];
const OID_SHA256: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 2, 1];
const OID_SHA384: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 2, 2];
const OID_SHA512: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 2, 3];

const OID_HMAC_SHA1: &[u32] = &[1, 2, 840, 113_549, 2, 7];
const OID_HMAC_SHA256: &[u32] = &[1, 2, 840, 113_549, 2, 9];
const OID_HMAC_SHA384: &[u32] = &[1, 2, 840, 113_549, 2, 10];
const OID_HMAC_SHA512: &[u32] = &[1, 2, 840, 113_549, 2, 11];

const OID_AES128_CBC: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 1, 2];
const OID_AES192_CBC: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 1, 22];
const OID_AES256_CBC: &[u32] = &[2, 16, 840, 1, 101, 3, 4, 1, 42];
const OID_DES_EDE3_CBC: &[u32] = &[1, 2, 840, 113_549, 3, 7];
const OID_RC2_CBC: &[u32] = &[1, 2, 840, 113_549, 3, 2];

const OID_BAG_KEY: &[u32] = &[1, 2, 840, 113_549, 1, 12, 10, 1, 1];
const OID_BAG_SHROUDED_KEY: &[u32] = &[1, 2, 840, 113_549, 1, 12, 10, 1, 2];
const OID_BAG_CERT: &[u32] = &[1, 2, 840, 113_549, 1, 12, 10, 1, 3];
const OID_BAG_SAFE_CONTENTS: &[u32] = &[1, 2, 840, 113_549, 1, 12, 10, 1, 6];

const OID_FRIENDLY_NAME: &[u32] = &[1, 2, 840, 113_549, 1, 9, 20];
const OID_LOCAL_KEY_ID: &[u32] = &[1, 2, 840, 113_549, 1, 9, 21];
const OID_X509_CERTIFICATE: &[u32] = &[1, 2, 840, 113_549, 1, 9, 22, 1];

const OID_KEY_RSA: &[u32] = &[1, 2, 840, 113_549, 1, 1, 1];
const OID_KEY_EC: &[u32] = &[1, 2, 840, 10_045, 2, 1];
const OID_KEY_DSA: &[u32] = &[1, 2, 840, 10_040, 4, 1];
const OID_KEY_ED25519: &[u32] = &[1, 3, 101, 112];

#[derive(Debug, Clone)]
pub struct DecodedPkcs12 {
    pub key_algorithm: &'static str,
    pub private_key_pkcs8: Vec<u8>,
    pub cert_chain: Vec<Vec<u8>>,
}

#[derive(Clone, Copy)]
pub(crate) enum HashAlg {
    Sha1,
    Sha256,
    Sha384,
    Sha512,
}

impl HashAlg {
    fn from_digest_oid(arcs: &[u32]) -> Result<Self, CertError> {
        if arcs == OID_SHA1 {
            Ok(Self::Sha1)
        } else if arcs == OID_SHA256 {
            Ok(Self::Sha256)
        } else if arcs == OID_SHA384 {
            Ok(Self::Sha384)
        } else if arcs == OID_SHA512 {
            Ok(Self::Sha512)
        } else {
            Err(CertError::UnsupportedAlgorithm(
                "unsupported PKCS#12 MAC digest OID",
            ))
        }
    }

    fn from_prf_oid(arcs: &[u32]) -> Result<Self, CertError> {
        if arcs == OID_HMAC_SHA1 {
            Ok(Self::Sha1)
        } else if arcs == OID_HMAC_SHA256 {
            Ok(Self::Sha256)
        } else if arcs == OID_HMAC_SHA384 {
            Ok(Self::Sha384)
        } else if arcs == OID_HMAC_SHA512 {
            Ok(Self::Sha512)
        } else {
            Err(CertError::UnsupportedAlgorithm(
                "unsupported PBKDF2 PRF OID",
            ))
        }
    }

    fn block_len(self) -> usize {
        match self {
            Self::Sha1 | Self::Sha256 => 64,
            Self::Sha384 | Self::Sha512 => 128,
        }
    }

    fn digest_len(self) -> usize {
        match self {
            Self::Sha1 => 20,
            Self::Sha256 => 32,
            Self::Sha384 => 48,
            Self::Sha512 => 64,
        }
    }

    fn digest(self, data: &[u8]) -> Vec<u8> {
        match self {
            Self::Sha1 => Sha1::digest(data).to_vec(),
            Self::Sha256 => Sha256::digest(data).to_vec(),
            Self::Sha384 => Sha384::digest(data).to_vec(),
            Self::Sha512 => Sha512::digest(data).to_vec(),
        }
    }

    fn hmac(self, key: &[u8], data: &[u8]) -> Result<Vec<u8>, CertError> {
        fn run<M: Mac + hmac::digest::KeyInit>(
            key: &[u8],
            data: &[u8],
        ) -> Result<Vec<u8>, CertError> {
            let mut mac = <M as Mac>::new_from_slice(key)
                .map_err(|_| CertError::InvalidFormat("invalid HMAC key"))?;
            mac.update(data);
            Ok(mac.finalize().into_bytes().to_vec())
        }
        match self {
            Self::Sha1 => run::<Hmac<Sha1>>(key, data),
            Self::Sha256 => run::<Hmac<Sha256>>(key, data),
            Self::Sha384 => run::<Hmac<Sha384>>(key, data),
            Self::Sha512 => run::<Hmac<Sha512>>(key, data),
        }
    }

    fn pbkdf2(self, password: &[u8], salt: &[u8], iterations: u32, key_len: usize) -> Vec<u8> {
        let mut out = vec![0u8; key_len];
        match self {
            Self::Sha1 => pbkdf2_hmac::<Sha1>(password, salt, iterations, &mut out),
            Self::Sha256 => pbkdf2_hmac::<Sha256>(password, salt, iterations, &mut out),
            Self::Sha384 => pbkdf2_hmac::<Sha384>(password, salt, iterations, &mut out),
            Self::Sha512 => pbkdf2_hmac::<Sha512>(password, salt, iterations, &mut out),
        }
        out
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn encode_pkcs12_password(password: &str, empty_as_zero_len: bool) -> Vec<u8> {
    if password.is_empty() && empty_as_zero_len {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(password.len() * 2 + 2);
    for unit in password.encode_utf16() {
        out.extend_from_slice(&unit.to_be_bytes());
    }
    out.extend_from_slice(&[0u8, 0u8]);
    out
}

/// RFC 7292 Appendix B.2 key, IV, or MAC key derivation function.
pub(crate) fn derive_pkcs12_key(
    alg: HashAlg,
    id: u8,
    password: &str,
    empty_as_zero_len: bool,
    salt: &[u8],
    iterations: u32,
    n: usize,
) -> Vec<u8> {
    if n == 0 {
        return Vec::new();
    }
    let v = alg.block_len();
    let u = alg.digest_len();
    let d_block = vec![id; v];

    let s_padded = pad_repeating(salt, v);
    let p_bytes = encode_pkcs12_password(password, empty_as_zero_len);
    let p_padded = pad_repeating(&p_bytes, v);

    let mut i_buf = Vec::with_capacity(s_padded.len() + p_padded.len());
    i_buf.extend_from_slice(&s_padded);
    i_buf.extend_from_slice(&p_padded);

    let c = n.div_ceil(u);
    let mut derived = Vec::with_capacity(c * u);

    for round in 1..=c {
        let mut seed = Vec::with_capacity(v + i_buf.len());
        seed.extend_from_slice(&d_block);
        seed.extend_from_slice(&i_buf);

        let mut a = alg.digest(&seed);
        for _ in 1..iterations {
            a = alg.digest(&a);
        }
        derived.extend_from_slice(&a);

        if round < c && !i_buf.is_empty() {
            let mut b = Vec::with_capacity(v);
            while b.len() < v {
                let take = (v - b.len()).min(a.len());
                b.extend_from_slice(&a[..take]);
            }
            for chunk in i_buf.chunks_exact_mut(v) {
                add_be_plus_one(chunk, &b);
            }
        }
    }

    derived.truncate(n);
    derived
}

fn pad_repeating(src: &[u8], v: usize) -> Vec<u8> {
    if src.is_empty() {
        return Vec::new();
    }
    let padded_len = src.len().div_ceil(v) * v;
    let mut out = Vec::with_capacity(padded_len);
    for i in 0..padded_len {
        out.push(src[i % src.len()]);
    }
    out
}

fn add_be_plus_one(dst: &mut [u8], b: &[u8]) {
    let mut carry: u16 = 1;
    for (d, &rhs) in dst.iter_mut().rev().zip(b.iter().rev()) {
        let sum = u16::from(*d) + u16::from(rhs) + carry;
        *d = (sum & 0xFF) as u8;
        carry = sum >> 8;
    }
}

fn parse_iterations(node: Option<&Tlv<'_>>) -> Result<u32, CertError> {
    let iters = match node {
        None => 1u64,
        Some(n) => n.as_u64()?,
    };
    if iters == 0 || iters > MAX_ITERATIONS {
        return Err(CertError::InvalidFormat(
            "PKCS#12 iteration count out of bounds",
        ));
    }
    u32::try_from(iters).map_err(|_| CertError::InvalidFormat("iteration count overflow"))
}

fn decrypt_cbc_padded<C>(
    cipher: C,
    iv: &[u8],
    ciphertext: &[u8],
    block_size: usize,
) -> Result<Vec<u8>, CertError>
where
    C: cbc::cipher::BlockDecryptMut + cbc::cipher::BlockCipher,
{
    if ciphertext.is_empty() || !ciphertext.len().is_multiple_of(block_size) {
        return Err(CertError::WrongPassword);
    }
    let dec = cbc::Decryptor::<C>::inner_iv_slice_init(cipher, iv)
        .map_err(|_| CertError::InvalidFormat("invalid CBC IV length"))?;
    let mut buf = ciphertext.to_vec();
    let plain = dec
        .decrypt_padded_mut::<Pkcs7>(&mut buf)
        .map_err(|_| CertError::WrongPassword)?;
    Ok(plain.to_vec())
}

fn decrypt_with_pbe_alg(
    alg_node: &Tlv<'_>,
    ciphertext: &[u8],
    password: &str,
    empty_as_zero_len: bool,
) -> Result<Vec<u8>, CertError> {
    let items = alg_node.expect_children(TAG_SEQUENCE)?;
    let alg_oid = items
        .first()
        .ok_or(CertError::InvalidFormat("AlgorithmIdentifier missing OID"))?
        .decode_oid_arcs()?;
    let params = items.get(1).ok_or(CertError::InvalidFormat(
        "PBE AlgorithmIdentifier missing parameters",
    ))?;

    if alg_oid == OID_PBES2 {
        return decrypt_pbes2(params, ciphertext, password);
    }

    let pbe_seq = params.expect_children(TAG_SEQUENCE)?;
    let salt = pbe_seq
        .first()
        .ok_or(CertError::InvalidFormat("PKCS12 PBE missing salt"))?
        .expect_primitive(TAG_OCTET_STRING)?;
    let iters = parse_iterations(pbe_seq.get(1))?;

    if alg_oid == OID_PBE_SHA_3KEY_TDES {
        let key = derive_pkcs12_key(
            HashAlg::Sha1,
            1,
            password,
            empty_as_zero_len,
            salt,
            iters,
            24,
        );
        let iv = derive_pkcs12_key(
            HashAlg::Sha1,
            2,
            password,
            empty_as_zero_len,
            salt,
            iters,
            8,
        );
        let cipher = TdesEde3::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid 3DES key length"))?;
        decrypt_cbc_padded(cipher, &iv, ciphertext, 8)
    } else if alg_oid == OID_PBE_SHA_2KEY_TDES {
        let key = derive_pkcs12_key(
            HashAlg::Sha1,
            1,
            password,
            empty_as_zero_len,
            salt,
            iters,
            16,
        );
        let iv = derive_pkcs12_key(
            HashAlg::Sha1,
            2,
            password,
            empty_as_zero_len,
            salt,
            iters,
            8,
        );
        let cipher = TdesEde2::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid 2-key 3DES key length"))?;
        decrypt_cbc_padded(cipher, &iv, ciphertext, 8)
    } else if alg_oid == OID_PBE_SHA_128_RC2 {
        let key = derive_pkcs12_key(
            HashAlg::Sha1,
            1,
            password,
            empty_as_zero_len,
            salt,
            iters,
            16,
        );
        let iv = derive_pkcs12_key(
            HashAlg::Sha1,
            2,
            password,
            empty_as_zero_len,
            salt,
            iters,
            8,
        );
        let cipher = Rc2::new_with_eff_key_len(&key, 128);
        decrypt_cbc_padded(cipher, &iv, ciphertext, 8)
    } else if alg_oid == OID_PBE_SHA_40_RC2 {
        let key = derive_pkcs12_key(
            HashAlg::Sha1,
            1,
            password,
            empty_as_zero_len,
            salt,
            iters,
            5,
        );
        let iv = derive_pkcs12_key(
            HashAlg::Sha1,
            2,
            password,
            empty_as_zero_len,
            salt,
            iters,
            8,
        );
        let cipher = Rc2::new_with_eff_key_len(&key, 40);
        decrypt_cbc_padded(cipher, &iv, ciphertext, 8)
    } else {
        Err(CertError::UnsupportedAlgorithm(
            "unsupported PKCS#12 PBE algorithm OID",
        ))
    }
}

fn decrypt_pbes2(
    params: &Tlv<'_>,
    ciphertext: &[u8],
    password: &str,
) -> Result<Vec<u8>, CertError> {
    let seq = params.expect_children(TAG_SEQUENCE)?;
    let kdf_alg = seq
        .first()
        .ok_or(CertError::InvalidFormat("PBES2 missing keyDerivationFunc"))?
        .expect_children(TAG_SEQUENCE)?;
    let enc_alg = seq
        .get(1)
        .ok_or(CertError::InvalidFormat("PBES2 missing encryptionScheme"))?
        .expect_children(TAG_SEQUENCE)?;

    let kdf_oid = kdf_alg
        .first()
        .ok_or(CertError::InvalidFormat("KDF missing OID"))?
        .decode_oid_arcs()?;
    if kdf_oid != OID_PBKDF2 {
        return Err(CertError::UnsupportedAlgorithm(
            "unsupported PBES2 KDF (expected PBKDF2)",
        ));
    }

    let kdf_params = kdf_alg
        .get(1)
        .ok_or(CertError::InvalidFormat("PBKDF2 missing parameters"))?
        .expect_children(TAG_SEQUENCE)?;
    let salt = kdf_params
        .first()
        .ok_or(CertError::InvalidFormat("PBKDF2 missing salt"))?
        .expect_primitive(TAG_OCTET_STRING)?;
    let iters = parse_iterations(kdf_params.get(1))?;

    let mut explicit_key_len: Option<usize> = None;
    let mut prf = HashAlg::Sha1;
    for opt in kdf_params.get(2..).unwrap_or(&[]) {
        match opt.tag {
            TAG_INTEGER => {
                let kl = opt.as_u64()?;
                explicit_key_len = Some(
                    usize::try_from(kl)
                        .map_err(|_| CertError::InvalidFormat("PBKDF2 keyLength overflow"))?,
                );
            }
            TAG_SEQUENCE => {
                let prf_seq = opt.expect_children(TAG_SEQUENCE)?;
                let prf_oid = prf_seq
                    .first()
                    .ok_or(CertError::InvalidFormat("PBKDF2 PRF missing OID"))?
                    .decode_oid_arcs()?;
                prf = HashAlg::from_prf_oid(&prf_oid)?;
            }
            _ => {}
        }
    }

    let enc_oid = enc_alg
        .first()
        .ok_or(CertError::InvalidFormat(
            "PBES2 encryptionScheme missing OID",
        ))?
        .decode_oid_arcs()?;
    let enc_param = enc_alg.get(1).ok_or(CertError::InvalidFormat(
        "PBES2 encryptionScheme missing params",
    ))?;

    if enc_oid == OID_AES128_CBC {
        let key_len = explicit_key_len.unwrap_or(16);
        let iv = enc_param.expect_primitive(TAG_OCTET_STRING)?;
        let key = prf.pbkdf2(password.as_bytes(), salt, iters, key_len);
        let cipher = Aes128::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid AES-128 key length"))?;
        decrypt_cbc_padded(cipher, iv, ciphertext, 16)
    } else if enc_oid == OID_AES192_CBC {
        let key_len = explicit_key_len.unwrap_or(24);
        let iv = enc_param.expect_primitive(TAG_OCTET_STRING)?;
        let key = prf.pbkdf2(password.as_bytes(), salt, iters, key_len);
        let cipher = Aes192::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid AES-192 key length"))?;
        decrypt_cbc_padded(cipher, iv, ciphertext, 16)
    } else if enc_oid == OID_AES256_CBC {
        let key_len = explicit_key_len.unwrap_or(32);
        let iv = enc_param.expect_primitive(TAG_OCTET_STRING)?;
        let key = prf.pbkdf2(password.as_bytes(), salt, iters, key_len);
        let cipher = Aes256::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid AES-256 key length"))?;
        decrypt_cbc_padded(cipher, iv, ciphertext, 16)
    } else if enc_oid == OID_DES_EDE3_CBC {
        let key_len = explicit_key_len.unwrap_or(24);
        let iv = enc_param.expect_primitive(TAG_OCTET_STRING)?;
        let key = prf.pbkdf2(password.as_bytes(), salt, iters, key_len);
        let cipher = TdesEde3::new_from_slice(&key)
            .map_err(|_| CertError::InvalidFormat("invalid DES-EDE3 key length"))?;
        decrypt_cbc_padded(cipher, iv, ciphertext, 8)
    } else if enc_oid == OID_RC2_CBC {
        let rc2_seq = enc_param.expect_children(TAG_SEQUENCE)?;
        let (eff_bits, iv_node) = if rc2_seq.len() >= 2 && rc2_seq[0].tag == TAG_INTEGER {
            let ver = rc2_seq[0].as_u64()?;
            let bits = match ver {
                160 => 40,
                120 => 64,
                58 => 128,
                v if (1..=1024).contains(&v) => v as usize,
                _ => {
                    return Err(CertError::UnsupportedAlgorithm(
                        "unsupported RC2 parameterVersion",
                    ));
                }
            };
            (bits, &rc2_seq[1])
        } else {
            let iv_n = rc2_seq
                .first()
                .ok_or(CertError::InvalidFormat("RC2-CBC missing IV"))?;
            (32usize, iv_n)
        };
        let iv = iv_node.expect_primitive(TAG_OCTET_STRING)?;
        let key_len = explicit_key_len.unwrap_or_else(|| eff_bits.div_ceil(8));
        if !(1..=128).contains(&key_len) {
            return Err(CertError::InvalidFormat("invalid RC2 key length"));
        }
        let key = prf.pbkdf2(password.as_bytes(), salt, iters, key_len);
        let cipher = Rc2::new_with_eff_key_len(&key, eff_bits);
        decrypt_cbc_padded(cipher, iv, ciphertext, 8)
    } else {
        Err(CertError::UnsupportedAlgorithm(
            "unsupported PBES2 cipher OID",
        ))
    }
}

fn verify_mac(
    mac_node: &Tlv<'_>,
    password: &str,
    auth_safe_bytes: &[u8],
) -> Result<bool, CertError> {
    let mac_seq = mac_node.expect_children(TAG_SEQUENCE)?;
    let digest_info = mac_seq
        .first()
        .ok_or(CertError::InvalidFormat("MacData missing DigestInfo"))?
        .expect_children(TAG_SEQUENCE)?;
    let alg_seq = digest_info
        .first()
        .ok_or(CertError::InvalidFormat("DigestInfo missing algorithm"))?
        .expect_children(TAG_SEQUENCE)?;
    let hash_oid = alg_seq
        .first()
        .ok_or(CertError::InvalidFormat("DigestInfo algorithm missing OID"))?
        .decode_oid_arcs()?;
    let hash_alg = HashAlg::from_digest_oid(&hash_oid)?;
    let expected_mac = digest_info
        .get(1)
        .ok_or(CertError::InvalidFormat("DigestInfo missing digest"))?
        .expect_primitive(TAG_OCTET_STRING)?;
    let salt = mac_seq
        .get(1)
        .ok_or(CertError::InvalidFormat("MacData missing salt"))?
        .expect_primitive(TAG_OCTET_STRING)?;
    let iters = parse_iterations(mac_seq.get(2))?;

    let mac_key = derive_pkcs12_key(
        hash_alg,
        3,
        password,
        false,
        salt,
        iters,
        hash_alg.digest_len(),
    );
    let computed = hash_alg.hmac(&mac_key, auth_safe_bytes)?;
    if constant_time_eq(&computed, expected_mac) {
        return Ok(false);
    }
    if password.is_empty() {
        let zero_key = derive_pkcs12_key(
            hash_alg,
            3,
            password,
            true,
            salt,
            iters,
            hash_alg.digest_len(),
        );
        let computed_zero = hash_alg.hmac(&zero_key, auth_safe_bytes)?;
        if constant_time_eq(&computed_zero, expected_mac) {
            return Ok(true);
        }
    }
    Err(CertError::WrongPassword)
}

fn detect_pkcs8_key_algorithm(pkcs8_der: &[u8]) -> Result<&'static str, CertError> {
    let pki = Tlv::parse_single(pkcs8_der)?;
    let fields = pki.expect_children(TAG_SEQUENCE)?;
    let alg_seq = fields
        .get(1)
        .ok_or(CertError::InvalidFormat("PrivateKeyInfo missing algorithm"))?
        .expect_children(TAG_SEQUENCE)?;
    let oid = alg_seq
        .first()
        .ok_or(CertError::InvalidFormat(
            "PrivateKeyInfo AlgorithmIdentifier missing OID",
        ))?
        .decode_oid_arcs()?;
    if oid == OID_KEY_RSA {
        Ok("RSA")
    } else if oid == OID_KEY_EC {
        Ok("EC")
    } else if oid == OID_KEY_DSA {
        Ok("DSA")
    } else if oid == OID_KEY_ED25519 {
        Ok("Ed25519")
    } else {
        Err(CertError::UnsupportedAlgorithm(
            "unsupported private key algorithm OID",
        ))
    }
}

fn extract_local_key_id(attrs_node: Option<&Tlv<'_>>) -> Result<Option<Vec<u8>>, CertError> {
    let Some(attrs) = attrs_node else {
        return Ok(None);
    };
    for attr in attrs.expect_children(TAG_SET)? {
        let seq = attr.expect_children(TAG_SEQUENCE)?;
        let Some(oid_node) = seq.first() else {
            continue;
        };
        let oid = oid_node.decode_oid_arcs()?;
        if oid == OID_LOCAL_KEY_ID {
            let val_set = seq
                .get(1)
                .ok_or(CertError::InvalidFormat(
                    "PKCS9 attribute missing value set",
                ))?
                .expect_children(TAG_SET)?;
            if let Some(first_val) = val_set.first() {
                return Ok(Some(first_val.expect_primitive(TAG_OCTET_STRING)?.to_vec()));
            }
        }
    }
    Ok(None)
}

fn decrypt_content_or_retry(
    alg_node: &Tlv<'_>,
    ciphertext: &[u8],
    password: &str,
    empty_as_zero_len: bool,
    has_mac: bool,
) -> Result<Vec<u8>, CertError> {
    match decrypt_with_pbe_alg(alg_node, ciphertext, password, empty_as_zero_len) {
        Ok(plain) => Ok(plain),
        Err(CertError::WrongPassword) if !has_mac && password.is_empty() && !empty_as_zero_len => {
            decrypt_with_pbe_alg(alg_node, ciphertext, password, true)
        }
        Err(e) => Err(e),
    }
}

struct BagCollector {
    keys: Vec<(Option<Vec<u8>>, Vec<u8>)>,
    certs: Vec<(Option<Vec<u8>>, Vec<u8>)>,
}

fn collect_safe_contents(
    node: &Tlv<'_>,
    password: &str,
    empty_as_zero_len: bool,
    has_mac: bool,
    out: &mut BagCollector,
    depth: usize,
) -> Result<(), CertError> {
    if depth > 8 {
        return Err(CertError::InvalidFormat("SafeContents nesting too deep"));
    }
    for bag_node in node.expect_children(TAG_SEQUENCE)? {
        let bag_seq = bag_node.expect_children(TAG_SEQUENCE)?;
        let bag_id = bag_seq
            .first()
            .ok_or(CertError::InvalidFormat("SafeBag missing bagId"))?
            .decode_oid_arcs()?;
        let explicit_val = bag_seq
            .get(1)
            .ok_or(CertError::InvalidFormat("SafeBag missing bagValue"))?
            .expect_children(TAG_CONTEXT_CONSTRUCTED_0)?;
        let bag_val = explicit_val
            .first()
            .ok_or(CertError::InvalidFormat("SafeBag empty [0] value"))?;
        let local_key_id = extract_local_key_id(bag_seq.get(2))?;

        if bag_id == OID_BAG_KEY {
            out.keys.push((local_key_id, bag_val.raw.to_vec()));
        } else if bag_id == OID_BAG_SHROUDED_KEY {
            let epki = bag_val.expect_children(TAG_SEQUENCE)?;
            let enc_alg = epki.first().ok_or(CertError::InvalidFormat(
                "EncryptedPrivateKeyInfo missing algorithm",
            ))?;
            let enc_data = epki
                .get(1)
                .ok_or(CertError::InvalidFormat(
                    "EncryptedPrivateKeyInfo missing encryptedData",
                ))?
                .read_octet_bytes()?;
            let pkcs8 =
                decrypt_content_or_retry(enc_alg, &enc_data, password, empty_as_zero_len, has_mac)?;
            if Tlv::parse_single(&pkcs8).is_err() {
                return Err(CertError::WrongPassword);
            }
            out.keys.push((local_key_id, pkcs8));
        } else if bag_id == OID_BAG_CERT {
            let cbag = bag_val.expect_children(TAG_SEQUENCE)?;
            let cert_type = cbag
                .first()
                .ok_or(CertError::InvalidFormat("CertBag missing certId"))?
                .decode_oid_arcs()?;
            if cert_type == OID_X509_CERTIFICATE {
                let explicit_cert = cbag
                    .get(1)
                    .ok_or(CertError::InvalidFormat("CertBag missing certValue"))?
                    .expect_children(TAG_CONTEXT_CONSTRUCTED_0)?;
                let cert_octet = explicit_cert
                    .first()
                    .ok_or(CertError::InvalidFormat("CertBag empty certValue"))?;
                let cert_der = cert_octet.read_octet_bytes()?;
                Tlv::parse_single(&cert_der)?.expect_children(TAG_SEQUENCE)?;
                out.certs.push((local_key_id, cert_der));
            }
        } else if bag_id == OID_BAG_SAFE_CONTENTS {
            collect_safe_contents(
                bag_val,
                password,
                empty_as_zero_len,
                has_mac,
                out,
                depth + 1,
            )?;
        }
    }
    Ok(())
}

/// Decodes a RFC 7292 PKCS#12 keystore into key algorithm name, PKCS#8 key DER, and X.509 DER chain.
pub fn decode_pkcs12(p12: &[u8], password: &str) -> Result<DecodedPkcs12, CertError> {
    let pfx = Tlv::parse_single(p12)?;
    let pfx_fields = pfx.expect_children(TAG_SEQUENCE)?;
    let version = pfx_fields
        .first()
        .ok_or(CertError::InvalidFormat("Pfx missing version"))?
        .as_u64()?;
    if version != 3 {
        return Err(CertError::InvalidFormat("unsupported PKCS#12 Pfx version"));
    }

    let auth_safe_ci = pfx_fields
        .get(1)
        .ok_or(CertError::InvalidFormat("Pfx missing authSafe"))?
        .expect_children(TAG_SEQUENCE)?;
    let auth_type = auth_safe_ci
        .first()
        .ok_or(CertError::InvalidFormat(
            "authSafe ContentInfo missing contentType",
        ))?
        .decode_oid_arcs()?;
    if auth_type != OID_PKCS7_DATA {
        return Err(CertError::UnsupportedAlgorithm(
            "unsupported authSafe ContentInfo type",
        ));
    }
    let auth_explicit = auth_safe_ci
        .get(1)
        .ok_or(CertError::InvalidFormat("authSafe missing content"))?
        .expect_children(TAG_CONTEXT_CONSTRUCTED_0)?;
    let auth_bytes = auth_explicit
        .first()
        .ok_or(CertError::InvalidFormat("authSafe empty content"))?
        .read_octet_bytes()?;

    let mac_node = pfx_fields.get(2);
    let has_mac = mac_node.is_some();
    let empty_as_zero_len = match mac_node {
        Some(m) => verify_mac(m, password, &auth_bytes)?,
        None => false,
    };

    let auth_safe_tlv = Tlv::parse_single(&auth_bytes)?;
    let content_infos = auth_safe_tlv.expect_children(TAG_SEQUENCE)?;
    let mut collector = BagCollector {
        keys: Vec::new(),
        certs: Vec::new(),
    };

    for ci_node in content_infos {
        let ci = ci_node.expect_children(TAG_SEQUENCE)?;
        let ct = ci
            .first()
            .ok_or(CertError::InvalidFormat("ContentInfo missing contentType"))?
            .decode_oid_arcs()?;
        let Some(content_wrapper) = ci.get(1) else {
            continue;
        };
        let inner = content_wrapper
            .expect_children(TAG_CONTEXT_CONSTRUCTED_0)?
            .first()
            .ok_or(CertError::InvalidFormat("ContentInfo empty [0] content"))?;

        if ct == OID_PKCS7_DATA {
            let safe_bytes = inner.read_octet_bytes()?;
            let safe_tlv = Tlv::parse_single(&safe_bytes)?;
            collect_safe_contents(
                &safe_tlv,
                password,
                empty_as_zero_len,
                has_mac,
                &mut collector,
                0,
            )?;
        } else if ct == OID_PKCS7_ENCRYPTED_DATA {
            let enc_data = inner.expect_children(TAG_SEQUENCE)?;
            let eci = enc_data
                .get(1)
                .ok_or(CertError::InvalidFormat(
                    "EncryptedData missing encryptedContentInfo",
                ))?
                .expect_children(TAG_SEQUENCE)?;
            let enc_alg = eci.get(1).ok_or(CertError::InvalidFormat(
                "EncryptedContentInfo missing algorithm",
            ))?;
            let Some(enc_content_node) = eci.get(2) else {
                continue;
            };
            let ciphertext = enc_content_node.read_octet_bytes()?;
            let plain = decrypt_content_or_retry(
                enc_alg,
                &ciphertext,
                password,
                empty_as_zero_len,
                has_mac,
            )?;
            let safe_tlv = Tlv::parse_single(&plain).map_err(|_| CertError::WrongPassword)?;
            collect_safe_contents(
                &safe_tlv,
                password,
                empty_as_zero_len,
                has_mac,
                &mut collector,
                0,
            )?;
        }
    }

    let (key_id, private_key_pkcs8) = collector
        .keys
        .into_iter()
        .next()
        .ok_or(CertError::InvalidFormat("PKCS#12 contains no private key"))?;
    if collector.certs.is_empty() {
        return Err(CertError::InvalidFormat("PKCS#12 contains no certificate"));
    }

    let key_algorithm = detect_pkcs8_key_algorithm(&private_key_pkcs8)?;

    let mut cert_chain = Vec::with_capacity(collector.certs.len());
    if let Some(target_kid) = key_id {
        if let Some(leaf_idx) = collector
            .certs
            .iter()
            .position(|(cid, _)| cid.as_deref() == Some(target_kid.as_slice()))
        {
            for (i, (_, cert)) in collector.certs.into_iter().enumerate() {
                if i == leaf_idx {
                    cert_chain.insert(0, cert);
                } else {
                    cert_chain.push(cert);
                }
            }
        } else {
            cert_chain.extend(collector.certs.into_iter().map(|(_, c)| c));
        }
    } else {
        cert_chain.extend(collector.certs.into_iter().map(|(_, c)| c));
    }

    Ok(DecodedPkcs12 {
        key_algorithm,
        private_key_pkcs8,
        cert_chain,
    })
}

fn encrypt_pbes2_aes256(plaintext: &[u8], password: &str) -> Result<(Vec<u8>, Vec<u8>), CertError> {
    let mut salt = [0u8; 16];
    let mut iv = [0u8; 16];
    getrandom::getrandom(&mut salt)
        .map_err(|_| CertError::InvalidFormat("CSPRNG failure generating salt"))?;
    getrandom::getrandom(&mut iv)
        .map_err(|_| CertError::InvalidFormat("CSPRNG failure generating IV"))?;

    let key = HashAlg::Sha256.pbkdf2(password.as_bytes(), &salt, ENCODE_ITERATIONS as u32, 32);
    let enc = cbc::Encryptor::<Aes256>::new_from_slices(&key, &iv)
        .map_err(|_| CertError::InvalidFormat("invalid AES-256 key/IV length"))?;
    let mut buf = vec![0u8; plaintext.len() + 16];
    buf[..plaintext.len()].copy_from_slice(plaintext);
    let encrypted = enc
        .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
        .map_err(|_| CertError::InvalidFormat("AES-256 PKCS7 encryption failure"))?
        .to_vec();

    let pbkdf2_oid = encode_oid(OID_PBKDF2)?;
    let salt_der = octet_string(&salt);
    let iter_der = integer_u64(ENCODE_ITERATIONS);
    let key_len_der = integer_u64(32);
    let hmac_sha256_oid = encode_oid(OID_HMAC_SHA256)?;
    let n = null();
    let prf_alg = sequence(&[&hmac_sha256_oid, &n]);
    let pbkdf2_params = sequence(&[&salt_der, &iter_der, &key_len_der, &prf_alg]);
    let kdf_alg = sequence(&[&pbkdf2_oid, &pbkdf2_params]);

    let aes_oid = encode_oid(OID_AES256_CBC)?;
    let iv_der = octet_string(&iv);
    let enc_alg = sequence(&[&aes_oid, &iv_der]);

    let pbes2_oid = encode_oid(OID_PBES2)?;
    let pbes2_params = sequence(&[&kdf_alg, &enc_alg]);
    let alg_id = sequence(&[&pbes2_oid, &pbes2_params]);

    Ok((alg_id, encrypted))
}

fn build_bag_attributes(
    friendly_name: &str,
    local_key_id: Option<&[u8]>,
) -> Result<Vec<u8>, CertError> {
    let mut attrs: Vec<Vec<u8>> = Vec::with_capacity(2);
    if let Some(kid) = local_key_id {
        let oid = encode_oid(OID_LOCAL_KEY_ID)?;
        let val = octet_string(kid);
        let val_set = set(&[&val]);
        attrs.push(sequence(&[&oid, &val_set]));
    }
    if !friendly_name.is_empty() {
        let oid = encode_oid(OID_FRIENDLY_NAME)?;
        let val = bmp_string(friendly_name);
        let val_set = set(&[&val]);
        attrs.push(sequence(&[&oid, &val_set]));
    }
    let refs: Vec<&[u8]> = attrs.iter().map(Vec::as_slice).collect();
    Ok(set(&refs))
}

/// Encodes a PKCS#8 private key and X.509 DER certificate chain into a RFC 7292 PKCS#12 bundle
/// using PBES2 (`PBKDF2-HMAC-SHA256` + `AES-256-CBC`) and `HMAC-SHA256` `MacData`.
pub fn encode_pkcs12(
    pkcs8_der: &[u8],
    cert_chain: &[&[u8]],
    friendly_name: &str,
    password: &str,
) -> Result<Vec<u8>, CertError> {
    detect_pkcs8_key_algorithm(pkcs8_der)?;
    if cert_chain.is_empty() {
        return Err(CertError::InvalidFormat(
            "cannot encode PKCS#12 without certificate",
        ));
    }
    for cert_der in cert_chain {
        Tlv::parse_single(cert_der)?.expect_children(TAG_SEQUENCE)?;
    }

    let local_key_id = Sha1::digest(cert_chain[0]);

    // 1. Key SafeContents -> ContentInfo(data)
    let (key_alg_id, enc_key_bytes) = encrypt_pbes2_aes256(pkcs8_der, password)?;
    let enc_key_octet = octet_string(&enc_key_bytes);
    let epki = sequence(&[&key_alg_id, &enc_key_octet]);
    let key_bag_oid = encode_oid(OID_BAG_SHROUDED_KEY)?;
    let key_bag_val = context_explicit(0, &epki);
    let key_attrs = build_bag_attributes(friendly_name, Some(local_key_id.as_slice()))?;
    let key_bag = sequence(&[&key_bag_oid, &key_bag_val, &key_attrs]);
    let key_safe_contents = sequence(&[&key_bag]);
    let key_safe_octet = octet_string(&key_safe_contents);
    let data_oid = encode_oid(OID_PKCS7_DATA)?;
    let key_ci_content = context_explicit(0, &key_safe_octet);
    let key_ci = sequence(&[&data_oid, &key_ci_content]);

    // 2. Cert SafeContents -> ContentInfo(encryptedData)
    let cert_bag_oid = encode_oid(OID_BAG_CERT)?;
    let x509_oid = encode_oid(OID_X509_CERTIFICATE)?;
    let mut cert_bags: Vec<Vec<u8>> = Vec::with_capacity(cert_chain.len());
    for (idx, cert_der) in cert_chain.iter().enumerate() {
        let cert_octet = octet_string(cert_der);
        let cert_explicit = context_explicit(0, &cert_octet);
        let cbag_seq = sequence(&[&x509_oid, &cert_explicit]);
        let bag_val = context_explicit(0, &cbag_seq);
        let kid = if idx == 0 {
            Some(local_key_id.as_slice())
        } else {
            None
        };
        let attrs = build_bag_attributes(friendly_name, kid)?;
        cert_bags.push(sequence(&[&cert_bag_oid, &bag_val, &attrs]));
    }
    let cert_bag_refs: Vec<&[u8]> = cert_bags.iter().map(Vec::as_slice).collect();
    let cert_safe_contents = sequence(&cert_bag_refs);

    let (cert_alg_id, enc_cert_bytes) = encrypt_pbes2_aes256(&cert_safe_contents, password)?;
    let enc_cert_implicit = wrap_tlv(TAG_CONTEXT_PRIMITIVE_0, &enc_cert_bytes);
    let eci = sequence(&[&data_oid, &cert_alg_id, &enc_cert_implicit]);
    let ed_ver = integer_u64(0);
    let encrypted_data = sequence(&[&ed_ver, &eci]);
    let enc_data_oid = encode_oid(OID_PKCS7_ENCRYPTED_DATA)?;
    let cert_ci_content = context_explicit(0, &encrypted_data);
    let cert_ci = sequence(&[&enc_data_oid, &cert_ci_content]);

    // 3. AuthenticatedSafe + Pfx authSafe
    let auth_safe = sequence(&[&key_ci, &cert_ci]);
    let auth_safe_octet = octet_string(&auth_safe);
    let auth_safe_ci_content = context_explicit(0, &auth_safe_octet);
    let auth_safe_ci = sequence(&[&data_oid, &auth_safe_ci_content]);

    // 4. MacData (HMAC-SHA256)
    let mut mac_salt = [0u8; 20];
    getrandom::getrandom(&mut mac_salt)
        .map_err(|_| CertError::InvalidFormat("CSPRNG failure generating MAC salt"))?;
    let mac_key = derive_pkcs12_key(
        HashAlg::Sha256,
        3,
        password,
        false,
        &mac_salt,
        ENCODE_ITERATIONS as u32,
        HashAlg::Sha256.digest_len(),
    );
    let mac_digest = HashAlg::Sha256.hmac(&mac_key, &auth_safe)?;
    let sha256_oid = encode_oid(OID_SHA256)?;
    let n = null();
    let mac_alg = sequence(&[&sha256_oid, &n]);
    let mac_digest_octet = octet_string(&mac_digest);
    let digest_info = sequence(&[&mac_alg, &mac_digest_octet]);
    let mac_salt_octet = octet_string(&mac_salt);
    let mac_iters = integer_u64(ENCODE_ITERATIONS);
    let mac_data = sequence(&[&digest_info, &mac_salt_octet, &mac_iters]);

    // 5. Pfx
    let pfx_ver = integer_u64(3);
    Ok(sequence(&[&pfx_ver, &auth_safe_ci, &mac_data]))
}
