//! Minimal RFC 5280 X.509 v3 DER certificate builder for Mumble client identity certs.

use crate::asn1::{
    TAG_GENERALIZED_TIME, TAG_SEQUENCE, TAG_UTC_TIME, Tlv, bit_string, context_explicit,
    encode_oid, integer_u64, null, sequence, set, utf8_string, wrap_tlv,
};
use crate::error::CertError;

const OID_CN: &[u32] = &[2, 5, 4, 3];
const OID_SHA256_WITH_RSA: &[u32] = &[1, 2, 840, 113_549, 1, 1, 11];

pub fn sha256_with_rsa_alg_id() -> Result<Vec<u8>, CertError> {
    let oid = encode_oid(OID_SHA256_WITH_RSA)?;
    let n = null();
    Ok(sequence(&[&oid, &n]))
}

fn build_cn_name(common_name: &str) -> Result<Vec<u8>, CertError> {
    if common_name.is_empty() {
        return Err(CertError::InvalidFormat("empty certificate commonName"));
    }
    let cn_oid = encode_oid(OID_CN)?;
    let cn_val = utf8_string(common_name);
    let atv = sequence(&[&cn_oid, &cn_val]);
    let rdn = set(&[&atv]);
    Ok(sequence(&[&rdn]))
}

pub(crate) fn civil_from_epoch_secs(epoch_sec: i64) -> (i64, i64, i64, i64, i64, i64) {
    let days = epoch_sec.div_euclid(86_400);
    let secs_of_day = epoch_sec.rem_euclid(86_400);
    let hour = secs_of_day / 3_600;
    let minute = (secs_of_day % 3_600) / 60;
    let second = secs_of_day % 60;

    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = mp + if mp < 10 { 3 } else { -9 };
    let year = y + if month <= 2 { 1 } else { 0 };

    (year, month, day, hour, minute, second)
}

fn encode_x509_time(epoch_sec: i64) -> Result<Vec<u8>, CertError> {
    let (year, month, day, hour, minute, second) = civil_from_epoch_secs(epoch_sec);
    if (1950..=2049).contains(&year) {
        let s = format!(
            "{:02}{:02}{:02}{:02}{:02}{:02}Z",
            year % 100,
            month,
            day,
            hour,
            minute,
            second
        );
        Ok(wrap_tlv(TAG_UTC_TIME, s.as_bytes()))
    } else if (2050..=9999).contains(&year) {
        let s = format!("{year:04}{month:02}{day:02}{hour:02}{minute:02}{second:02}Z");
        Ok(wrap_tlv(TAG_GENERALIZED_TIME, s.as_bytes()))
    } else {
        Err(CertError::InvalidFormat(
            "certificate validity year out of RFC 5280 range",
        ))
    }
}

/// Builds a DER-encoded X.509 v3 `TBSCertificate` signed with `sha256WithRSAEncryption`.
pub fn build_tbs_cert(
    common_name: &str,
    serial: u64,
    not_before_epoch_sec: i64,
    not_after_epoch_sec: i64,
    spki_der: &[u8],
) -> Result<Vec<u8>, CertError> {
    if serial == 0 {
        return Err(CertError::InvalidFormat(
            "X.509 serialNumber must be positive",
        ));
    }
    if not_after_epoch_sec <= not_before_epoch_sec {
        return Err(CertError::InvalidFormat("notAfter must be after notBefore"));
    }
    Tlv::parse_single(spki_der)?.expect_children(TAG_SEQUENCE)?;

    let version = context_explicit(0, &integer_u64(2));
    let serial_der = integer_u64(serial);
    let sig_alg = sha256_with_rsa_alg_id()?;
    let issuer = build_cn_name(common_name)?;
    let nb = encode_x509_time(not_before_epoch_sec)?;
    let na = encode_x509_time(not_after_epoch_sec)?;
    let validity = sequence(&[&nb, &na]);
    let subject = build_cn_name(common_name)?;

    Ok(sequence(&[
        &version,
        &serial_der,
        &sig_alg,
        &issuer,
        &validity,
        &subject,
        spki_der,
    ]))
}

/// Assembles a complete DER-encoded X.509 certificate from `TBSCertificate` and its RSA signature.
pub fn assemble_cert(tbs_der: &[u8], signature: &[u8]) -> Result<Vec<u8>, CertError> {
    if signature.is_empty() {
        return Err(CertError::InvalidFormat("empty certificate signature"));
    }
    Tlv::parse_single(tbs_der)?.expect_children(TAG_SEQUENCE)?;
    let sig_alg = sha256_with_rsa_alg_id()?;
    let sig_bits = bit_string(signature);
    Ok(sequence(&[tbs_der, &sig_alg, &sig_bits]))
}
