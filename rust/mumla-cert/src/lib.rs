//! Pure safe Rust X.509 v3 DER and RFC 7292 PKCS#12 engine for Mumla.
//!
//! Replaces SpongyCastle (`core`, `prov`, `pkix`) with deterministic, zero-`unsafe` ASN.1 BER/DER
//! handling, supporting legacy SpongyCastle 3DES/RC2 BER keystores, Mumble desktop unencrypted
//! `KeyBag` keystores, and modern PBES2 (`PBKDF2-HMAC-SHA256` + `AES-256-CBC`) bundles.

#![forbid(unsafe_code)]

pub mod asn1;
pub mod error;
pub mod pkcs12;
pub mod x509;

pub use error::CertError;
pub use pkcs12::{DecodedPkcs12, decode_pkcs12, encode_pkcs12};
pub use x509::{assemble_cert, build_tbs_cert};

#[cfg(test)]
mod tests {
    use super::*;
    use crate::asn1::{
        TAG_GENERALIZED_TIME, TAG_OCTET_STRING, TAG_SEQUENCE, TAG_UTC_TIME, Tlv, bit_string,
        bmp_string, context_explicit, encode_oid, integer_u64, null, octet_string, sequence, set,
        wrap_tlv,
    };
    use crate::pkcs12::derive_pkcs12_key;
    use cbc::cipher::{BlockEncryptMut, InnerIvInit, KeyInit, block_padding::Pkcs7};
    use des::TdesEde3;
    use hmac::{Hmac, Mac};
    use rc2::Rc2;
    use sha1::Sha1;
    use sha2::{Digest, Sha256};

    fn dummy_rsa_pkcs8() -> Vec<u8> {
        let oid = encode_oid(&[1, 2, 840, 113_549, 1, 1, 1]).unwrap();
        let n = null();
        let alg = sequence(&[&oid, &n]);
        let v0 = integer_u64(0);
        let key_body = octet_string(&[0x30, 0x03, 0x02, 0x01, 0x00]);
        sequence(&[&v0, &alg, &key_body])
    }

    fn dummy_spki() -> Vec<u8> {
        let oid = encode_oid(&[1, 2, 840, 113_549, 1, 1, 1]).unwrap();
        let n = null();
        let alg = sequence(&[&oid, &n]);
        let bits = bit_string(&[0x30, 0x03, 0x02, 0x01, 0x05]);
        sequence(&[&alg, &bits])
    }

    fn wrap_indefinite(tag: u8, body: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(body.len() + 4);
        out.push(tag);
        out.push(0x80);
        out.extend_from_slice(body);
        out.push(0x00);
        out.push(0x00);
        out
    }

    #[test]
    fn x509_time_formats_and_dates() {
        assert_eq!(x509::civil_from_epoch_secs(0), (1970, 1, 1, 0, 0, 0));
        assert_eq!(
            x509::civil_from_epoch_secs(1_797_408_000),
            (2026, 12, 16, 8, 0, 0)
        );

        let spki = dummy_spki();
        // 2026-12-16 -> 2046-12-16 (both UTCTime)
        let tbs_utc =
            build_tbs_cert("Humla Client", 1, 1_797_408_000, 2_428_560_000, &spki).unwrap();
        let tbs_seq = Tlv::parse_single(&tbs_utc).unwrap();
        let fields = tbs_seq.expect_children(TAG_SEQUENCE).unwrap();
        let validity = fields[4].expect_children(TAG_SEQUENCE).unwrap();
        assert_eq!(validity[0].tag, TAG_UTC_TIME);
        assert_eq!(validity[1].tag, TAG_UTC_TIME);

        // 2051-01-01 -> GeneralizedTime
        let tbs_gen =
            build_tbs_cert("Humla Client", 7, 1_797_408_000, 2_556_144_000, &spki).unwrap();
        let tlv_gen = Tlv::parse_single(&tbs_gen).unwrap();
        let fields_gen = tlv_gen.expect_children(TAG_SEQUENCE).unwrap();
        let validity_gen = fields_gen[4].expect_children(TAG_SEQUENCE).unwrap();
        assert_eq!(validity_gen[0].tag, TAG_UTC_TIME);
        assert_eq!(validity_gen[1].tag, TAG_GENERALIZED_TIME);

        let full = assemble_cert(&tbs_gen, &[0xAB; 32]).unwrap();
        assert_eq!(Tlv::parse_single(&full).unwrap().tag, TAG_SEQUENCE);
    }

    #[test]
    fn pbes2_encode_decode_round_trip_and_errors() {
        let pkcs8 = dummy_rsa_pkcs8();
        let tbs = build_tbs_cert(
            "Humla Client",
            1,
            1_797_408_000,
            2_428_560_000,
            &dummy_spki(),
        )
        .unwrap();
        let leaf = assemble_cert(&tbs, &[0x11; 32]).unwrap();
        let ca = assemble_cert(&tbs, &[0x22; 32]).unwrap();

        for pw in ["", "secret-pass-42"] {
            let p12 = encode_pkcs12(&pkcs8, &[&leaf, &ca], "Humla Key", pw).unwrap();
            let decoded = decode_pkcs12(&p12, pw).unwrap();
            assert_eq!(decoded.key_algorithm, "RSA");
            assert_eq!(decoded.private_key_pkcs8, pkcs8);
            assert_eq!(decoded.cert_chain, vec![leaf.clone(), ca.clone()]);

            assert_eq!(
                decode_pkcs12(&p12, "wrong-password").unwrap_err(),
                CertError::WrongPassword
            );
        }

        assert!(matches!(
            decode_pkcs12(b"not-a-pkcs12-blob", ""),
            Err(CertError::InvalidFormat(_))
        ));
    }

    #[test]
    fn decodes_unencrypted_mumble_desktop_keybag_without_mac() {
        let pkcs8 = dummy_rsa_pkcs8();
        let tbs =
            build_tbs_cert("Desktop", 2, 1_797_408_000, 2_428_560_000, &dummy_spki()).unwrap();
        let cert = assemble_cert(&tbs, &[0x33; 32]).unwrap();

        let key_bag = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 10, 1, 1]).unwrap(),
            &context_explicit(0, &pkcs8),
        ]);
        let cert_bag_inner = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 9, 22, 1]).unwrap(),
            &context_explicit(0, &octet_string(&cert)),
        ]);
        let cert_bag = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 10, 1, 3]).unwrap(),
            &context_explicit(0, &cert_bag_inner),
        ]);

        let data_oid = encode_oid(&[1, 2, 840, 113_549, 1, 7, 1]).unwrap();
        let safe = sequence(&[&key_bag, &cert_bag]);
        let ci = sequence(&[&data_oid, &context_explicit(0, &octet_string(&safe))]);
        let auth = sequence(&[&ci]);
        let auth_ci = sequence(&[&data_oid, &context_explicit(0, &octet_string(&auth))]);
        let pfx = sequence(&[&integer_u64(3), &auth_ci]);

        let decoded = decode_pkcs12(&pfx, "").unwrap();
        assert_eq!(decoded.key_algorithm, "RSA");
        assert_eq!(decoded.private_key_pkcs8, pkcs8);
        assert_eq!(decoded.cert_chain, vec![cert]);
    }

    #[test]
    fn decodes_spongycastle_ber_indefinite_3des_40bit_rc2_and_kid_reordering() {
        let pkcs8 = dummy_rsa_pkcs8();
        let tbs =
            build_tbs_cert("Legacy SC", 9, 1_797_408_000, 2_428_560_000, &dummy_spki()).unwrap();
        let ca_cert = assemble_cert(&tbs, &[0x44; 32]).unwrap();
        let leaf_cert = assemble_cert(&tbs, &[0x55; 32]).unwrap();
        let leaf_kid = Sha1::digest(&leaf_cert).to_vec();

        // Simulate legacy SpongyCastle PBE defaults: SHA-1 + 2048 iterations, empty password
        let k_salt = [0xA1u8; 8];
        let c_salt = [0xB2u8; 8];
        let m_salt = [0xC3u8; 20];
        let iters = 2048u32;

        // Wrap key with pbeWithSHAAnd3-KeyTripleDES-CBC (1.2.840.113549.1.12.1.3)
        // Use empty_as_zero_len = true here too to verify wrongPKCS12Zero fallback!
        let k_key = derive_pkcs12_key(
            crate::pkcs12::HashAlg::Sha1,
            1,
            "",
            true,
            &k_salt,
            iters,
            24,
        );
        let k_iv = derive_pkcs12_key(crate::pkcs12::HashAlg::Sha1, 2, "", true, &k_salt, iters, 8);
        let tdes = TdesEde3::new_from_slice(&k_key).unwrap();
        let enc_k = cbc::Encryptor::<TdesEde3>::inner_iv_slice_init(tdes, &k_iv).unwrap();
        let mut k_buf = vec![0u8; pkcs8.len() + 8];
        k_buf[..pkcs8.len()].copy_from_slice(&pkcs8);
        let enc_k_bytes = enc_k
            .encrypt_padded_mut::<Pkcs7>(&mut k_buf, pkcs8.len())
            .unwrap()
            .to_vec();

        let tdes_alg = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 1, 3]).unwrap(),
            &sequence(&[&octet_string(&k_salt), &integer_u64(u64::from(iters))]),
        ]);
        let epki = sequence(&[&tdes_alg, &octet_string(&enc_k_bytes)]);
        let kid_attr = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 9, 21]).unwrap(),
            &set(&[&octet_string(&leaf_kid)]),
        ]);
        let key_bag = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 10, 1, 2]).unwrap(),
            &context_explicit(0, &epki),
            &set(&[&kid_attr]),
        ]);
        let key_safe = sequence(&[&key_bag]);
        let data_oid = encode_oid(&[1, 2, 840, 113_549, 1, 7, 1]).unwrap();
        let key_ci = sequence(&[&data_oid, &context_explicit(0, &octet_string(&key_safe))]);

        // Put CA cert first (without localKeyId), leaf cert second (with matching localKeyId)
        let ca_bag = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 10, 1, 3]).unwrap(),
            &context_explicit(
                0,
                &sequence(&[
                    &encode_oid(&[1, 2, 840, 113_549, 1, 9, 22, 1]).unwrap(),
                    &context_explicit(0, &octet_string(&ca_cert)),
                ]),
            ),
        ]);
        let name_attr = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 9, 20]).unwrap(),
            &set(&[&bmp_string("Humla Key")]),
        ]);
        let leaf_bag = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 10, 1, 3]).unwrap(),
            &context_explicit(
                0,
                &sequence(&[
                    &encode_oid(&[1, 2, 840, 113_549, 1, 9, 22, 1]).unwrap(),
                    &context_explicit(0, &octet_string(&leaf_cert)),
                ]),
            ),
            &set(&[&name_attr, &kid_attr]),
        ]);
        let cert_safe = sequence(&[&ca_bag, &leaf_bag]);

        // Encrypt cert_safe with pbeWithSHAAnd40BitRC2-CBC (1.2.840.113549.1.12.1.6)
        let c_key = derive_pkcs12_key(crate::pkcs12::HashAlg::Sha1, 1, "", true, &c_salt, iters, 5);
        let c_iv = derive_pkcs12_key(crate::pkcs12::HashAlg::Sha1, 2, "", true, &c_salt, iters, 8);
        let rc2 = Rc2::new_with_eff_key_len(&c_key, 40);
        let enc_c = cbc::Encryptor::<Rc2>::inner_iv_slice_init(rc2, &c_iv).unwrap();
        let mut c_buf = vec![0u8; cert_safe.len() + 8];
        c_buf[..cert_safe.len()].copy_from_slice(&cert_safe);
        let enc_c_bytes = enc_c
            .encrypt_padded_mut::<Pkcs7>(&mut c_buf, cert_safe.len())
            .unwrap()
            .to_vec();

        // Split into BER chunked constructed [0] (0xA0 0x80 0x04 chunk1 0x04 chunk2 0x00 0x00)
        let mid = enc_c_bytes.len() / 2;
        let mut chunk_body = Vec::new();
        chunk_body.extend_from_slice(&octet_string(&enc_c_bytes[..mid]));
        chunk_body.extend_from_slice(&octet_string(&enc_c_bytes[mid..]));
        let enc_content_ber = wrap_indefinite(0xA0, &chunk_body);

        let rc2_alg = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 12, 1, 6]).unwrap(),
            &sequence(&[&octet_string(&c_salt), &integer_u64(u64::from(iters))]),
        ]);
        let eci = sequence(&[&data_oid, &rc2_alg, &enc_content_ber]);
        let enc_data_indef = wrap_indefinite(TAG_SEQUENCE, &[integer_u64(0), eci].concat());
        let cert_ci = sequence(&[
            &encode_oid(&[1, 2, 840, 113_549, 1, 7, 6]).unwrap(),
            &context_explicit(0, &enc_data_indef),
        ]);

        let auth_safe = sequence(&[&key_ci, &cert_ci]);
        // Chunk authSafe using constructed BEROctetString (0x24 0x80 ... 0x00 0x00)
        let a_mid = auth_safe.len() / 2;
        let mut a_chunks = Vec::new();
        a_chunks.extend_from_slice(&wrap_tlv(TAG_OCTET_STRING, &auth_safe[..a_mid]));
        a_chunks.extend_from_slice(&wrap_tlv(TAG_OCTET_STRING, &auth_safe[a_mid..]));
        let ber_auth_octet = wrap_indefinite(0x24, &a_chunks);

        let auth_ci = sequence(&[&data_oid, &context_explicit(0, &ber_auth_octet)]);

        // MAC using SHA-1 + wrongPKCS12Zero = true
        let mac_key = derive_pkcs12_key(
            crate::pkcs12::HashAlg::Sha1,
            3,
            "",
            true,
            &m_salt,
            iters,
            20,
        );
        let mut mac = <Hmac<Sha1> as Mac>::new_from_slice(&mac_key).unwrap();
        mac.update(&auth_safe);
        let mac_bytes = mac.finalize().into_bytes();
        let di = sequence(&[
            &sequence(&[&encode_oid(&[1, 3, 14, 3, 2, 26]).unwrap(), &null()]),
            &octet_string(&mac_bytes),
        ]);
        let mac_data = sequence(&[&di, &octet_string(&m_salt), &integer_u64(u64::from(iters))]);

        let mut body = Vec::new();
        body.extend_from_slice(&integer_u64(3));
        body.extend_from_slice(&auth_ci);
        body.extend_from_slice(&mac_data);
        let pfx_clean = wrap_indefinite(TAG_SEQUENCE, &body);

        let decoded = decode_pkcs12(&pfx_clean, "").unwrap();
        assert_eq!(decoded.key_algorithm, "RSA");
        assert_eq!(decoded.private_key_pkcs8, pkcs8);
        // localKeyId must reorder leaf_cert to index 0 before ca_cert!
        assert_eq!(decoded.cert_chain, vec![leaf_cert, ca_cert]);

        let _ = Sha256::digest(b"");
    }
}
