//! Bounded BER/DER ASN.1 parser (including indefinite-length BER) and DER encoder.

use crate::error::CertError;

pub const TAG_BOOLEAN: u8 = 0x01;
pub const TAG_INTEGER: u8 = 0x02;
pub const TAG_BIT_STRING: u8 = 0x03;
pub const TAG_OCTET_STRING: u8 = 0x04;
pub const TAG_NULL: u8 = 0x05;
pub const TAG_OID: u8 = 0x06;
pub const TAG_UTF8_STRING: u8 = 0x0C;
pub const TAG_UTC_TIME: u8 = 0x17;
pub const TAG_GENERALIZED_TIME: u8 = 0x18;
pub const TAG_BMP_STRING: u8 = 0x1E;
pub const TAG_SEQUENCE: u8 = 0x30;
pub const TAG_SET: u8 = 0x31;
pub const TAG_CONTEXT_PRIMITIVE_0: u8 = 0x80;
pub const TAG_CONTEXT_CONSTRUCTED_0: u8 = 0xA0;

const MAX_ASN1_DEPTH: usize = 32;
pub const MAX_ASN1_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug, Clone)]
pub enum TlvValue<'a> {
    Primitive(&'a [u8]),
    Constructed(Vec<Tlv<'a>>),
}

#[derive(Debug, Clone)]
pub struct Tlv<'a> {
    pub tag: u8,
    pub raw: &'a [u8],
    pub value: TlvValue<'a>,
}

impl<'a> Tlv<'a> {
    pub fn parse_single(input: &'a [u8]) -> Result<Self, CertError> {
        if input.len() > MAX_ASN1_BYTES {
            return Err(CertError::InvalidFormat("ASN.1 input exceeds size limit"));
        }
        let (node, rest) = parse_node(input, 0)?;
        if !rest.is_empty() {
            return Err(CertError::InvalidFormat(
                "trailing bytes after top-level ASN.1 element",
            ));
        }
        Ok(node)
    }

    pub fn parse_single_allow_trailing(input: &'a [u8]) -> Result<(Self, &'a [u8]), CertError> {
        if input.len() > MAX_ASN1_BYTES {
            return Err(CertError::InvalidFormat("ASN.1 input exceeds size limit"));
        }
        parse_node(input, 0)
    }

    pub fn expect_children(&self, expected_tag: u8) -> Result<&[Tlv<'a>], CertError> {
        if self.tag != expected_tag {
            return Err(CertError::InvalidFormat("unexpected constructed ASN.1 tag"));
        }
        match &self.value {
            TlvValue::Constructed(items) => Ok(items.as_slice()),
            TlvValue::Primitive(_) => Err(CertError::InvalidFormat(
                "expected constructed ASN.1 element",
            )),
        }
    }

    pub fn children_any_tag(&self) -> Result<&[Tlv<'a>], CertError> {
        match &self.value {
            TlvValue::Constructed(items) => Ok(items.as_slice()),
            TlvValue::Primitive(_) => Err(CertError::InvalidFormat(
                "expected constructed ASN.1 element",
            )),
        }
    }

    pub fn expect_primitive(&self, expected_tag: u8) -> Result<&'a [u8], CertError> {
        if self.tag != expected_tag {
            return Err(CertError::InvalidFormat("unexpected primitive ASN.1 tag"));
        }
        match self.value {
            TlvValue::Primitive(bytes) => Ok(bytes),
            TlvValue::Constructed(_) => {
                Err(CertError::InvalidFormat("expected primitive ASN.1 element"))
            }
        }
    }

    /// Reads a primitive or constructed (possibly indefinite-length BER) octet string.
    pub fn read_octet_bytes(&self) -> Result<Vec<u8>, CertError> {
        let mut out = Vec::new();
        collect_octets(self, true, &mut out, 0)?;
        Ok(out)
    }

    pub fn as_u64(&self) -> Result<u64, CertError> {
        let bytes = self.expect_primitive(TAG_INTEGER)?;
        if bytes.is_empty() {
            return Err(CertError::InvalidFormat("empty ASN.1 INTEGER"));
        }
        if bytes[0] & 0x80 != 0 {
            return Err(CertError::InvalidFormat("negative ASN.1 INTEGER"));
        }
        let mut val = 0u64;
        for &b in bytes {
            val = val
                .checked_shl(8)
                .ok_or(CertError::InvalidFormat("ASN.1 INTEGER exceeds u64"))?;
            val |= u64::from(b);
        }
        Ok(val)
    }

    pub fn decode_oid_arcs(&self) -> Result<Vec<u32>, CertError> {
        let bytes = self.expect_primitive(TAG_OID)?;
        if bytes.is_empty() {
            return Err(CertError::InvalidFormat("empty OBJECT IDENTIFIER"));
        }
        let first = u32::from(bytes[0]);
        let (arc0, arc1) = if first < 40 {
            (0u32, first)
        } else if first < 80 {
            (1u32, first - 40)
        } else {
            (2u32, first - 80)
        };
        let mut arcs = Vec::with_capacity(bytes.len() + 1);
        arcs.push(arc0);
        arcs.push(arc1);

        let mut acc: u32 = 0;
        let mut in_subid = false;
        for &b in &bytes[1..] {
            if !in_subid && b == 0x80 {
                return Err(CertError::InvalidFormat("non-minimal OID subidentifier"));
            }
            in_subid = true;
            acc = acc
                .checked_shl(7)
                .ok_or(CertError::InvalidFormat("OID arc overflow"))?;
            acc |= u32::from(b & 0x7F);
            if b & 0x80 == 0 {
                arcs.push(acc);
                acc = 0;
                in_subid = false;
            }
        }
        if in_subid {
            return Err(CertError::InvalidFormat("truncated OID subidentifier"));
        }
        Ok(arcs)
    }
}

fn collect_octets(
    node: &Tlv<'_>,
    allow_context: bool,
    out: &mut Vec<u8>,
    depth: usize,
) -> Result<(), CertError> {
    if depth >= MAX_ASN1_DEPTH {
        return Err(CertError::InvalidFormat(
            "constructed OCTET STRING nesting too deep",
        ));
    }
    let valid_prim = node.tag == TAG_OCTET_STRING || (allow_context && (node.tag & 0xE0 == 0x80));
    let valid_cons =
        node.tag == (TAG_OCTET_STRING | 0x20) || (allow_context && (node.tag & 0xE0 == 0xA0));
    match &node.value {
        TlvValue::Primitive(bytes) if valid_prim => {
            if out.len().saturating_add(bytes.len()) > MAX_ASN1_BYTES {
                return Err(CertError::InvalidFormat("OCTET STRING exceeds size limit"));
            }
            out.extend_from_slice(bytes);
            Ok(())
        }
        TlvValue::Constructed(children) if valid_cons => {
            for child in children {
                collect_octets(child, false, out, depth + 1)?;
            }
            Ok(())
        }
        _ => Err(CertError::InvalidFormat(
            "expected OCTET STRING or BER chunks",
        )),
    }
}

fn parse_node(input: &[u8], depth: usize) -> Result<(Tlv<'_>, &[u8]), CertError> {
    if depth >= MAX_ASN1_DEPTH {
        return Err(CertError::InvalidFormat("ASN.1 nesting depth exceeded"));
    }
    let &tag = input
        .first()
        .ok_or(CertError::InvalidFormat("unexpected EOF reading ASN.1 tag"))?;
    if tag & 0x1F == 0x1F {
        return Err(CertError::InvalidFormat(
            "high-tag-number ASN.1 form unsupported",
        ));
    }
    let &len_byte = input.get(1).ok_or(CertError::InvalidFormat(
        "unexpected EOF reading ASN.1 length",
    ))?;

    let is_constructed = (tag & 0x20) != 0;
    if len_byte == 0x80 {
        if !is_constructed {
            return Err(CertError::InvalidFormat(
                "indefinite length on primitive ASN.1 tag",
            ));
        }
        let mut cursor = &input[2..];
        let mut children = Vec::new();
        loop {
            if cursor.len() >= 2 && cursor[0] == 0x00 && cursor[1] == 0x00 {
                let consumed = input.len() - (cursor.len() - 2);
                return Ok((
                    Tlv {
                        tag,
                        raw: &input[..consumed],
                        value: TlvValue::Constructed(children),
                    },
                    &cursor[2..],
                ));
            }
            if cursor.is_empty() {
                return Err(CertError::InvalidFormat(
                    "unterminated BER indefinite-length item",
                ));
            }
            let (child, rest) = parse_node(cursor, depth + 1)?;
            children.push(child);
            cursor = rest;
        }
    }

    let (hdr_len, content_len) = if len_byte < 0x80 {
        (2usize, usize::from(len_byte))
    } else {
        let num_bytes = usize::from(len_byte & 0x7F);
        if num_bytes == 0 || num_bytes > 4 {
            return Err(CertError::InvalidFormat("invalid ASN.1 length octets"));
        }
        let len_slice = input
            .get(2..2 + num_bytes)
            .ok_or(CertError::InvalidFormat("truncated ASN.1 length"))?;
        let mut len = 0usize;
        for &b in len_slice {
            len = len
                .checked_shl(8)
                .ok_or(CertError::InvalidFormat("ASN.1 length overflow"))?
                | usize::from(b);
        }
        (2 + num_bytes, len)
    };

    let end = hdr_len
        .checked_add(content_len)
        .ok_or(CertError::InvalidFormat("ASN.1 total length overflow"))?;
    let body = input
        .get(hdr_len..end)
        .ok_or(CertError::InvalidFormat("truncated ASN.1 value"))?;
    let raw = &input[..end];
    let rest = &input[end..];

    let value = if is_constructed {
        let mut children = Vec::new();
        let mut sub = body;
        while !sub.is_empty() {
            let (child, next) = parse_node(sub, depth + 1)?;
            children.push(child);
            sub = next;
        }
        TlvValue::Constructed(children)
    } else {
        TlvValue::Primitive(body)
    };

    Ok((Tlv { tag, raw, value }, rest))
}

pub fn encode_len(out: &mut Vec<u8>, len: usize) {
    if len < 0x80 {
        out.push(len as u8);
        return;
    }
    let bytes = len.to_be_bytes();
    let first_nz = bytes
        .iter()
        .position(|&b| b != 0)
        .unwrap_or(bytes.len() - 1);
    let count = bytes.len() - first_nz;
    out.push(0x80 | (count as u8));
    out.extend_from_slice(&bytes[first_nz..]);
}

pub fn push_tlv(out: &mut Vec<u8>, tag: u8, body: &[u8]) {
    out.push(tag);
    encode_len(out, body.len());
    out.extend_from_slice(body);
}

pub fn wrap_tlv(tag: u8, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 6);
    push_tlv(&mut out, tag, body);
    out
}

pub fn concat_tlv(tag: u8, parts: &[&[u8]]) -> Vec<u8> {
    let total: usize = parts.iter().map(|p| p.len()).sum();
    let mut out = Vec::with_capacity(total + 6);
    out.push(tag);
    encode_len(&mut out, total);
    for p in parts {
        out.extend_from_slice(p);
    }
    out
}

pub fn sequence(parts: &[&[u8]]) -> Vec<u8> {
    concat_tlv(TAG_SEQUENCE, parts)
}

pub fn set(parts: &[&[u8]]) -> Vec<u8> {
    concat_tlv(TAG_SET, parts)
}

pub fn octet_string(bytes: &[u8]) -> Vec<u8> {
    wrap_tlv(TAG_OCTET_STRING, bytes)
}

pub fn bit_string(bytes: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(bytes.len() + 1);
    body.push(0x00);
    body.extend_from_slice(bytes);
    wrap_tlv(TAG_BIT_STRING, &body)
}

pub fn null() -> Vec<u8> {
    vec![TAG_NULL, 0x00]
}

pub fn integer_u64(val: u64) -> Vec<u8> {
    let bytes = val.to_be_bytes();
    let first_nz = bytes
        .iter()
        .position(|&b| b != 0)
        .unwrap_or(bytes.len() - 1);
    let slice = &bytes[first_nz..];
    if slice[0] & 0x80 != 0 {
        let mut body = Vec::with_capacity(slice.len() + 1);
        body.push(0x00);
        body.extend_from_slice(slice);
        wrap_tlv(TAG_INTEGER, &body)
    } else {
        wrap_tlv(TAG_INTEGER, slice)
    }
}

pub fn encode_oid(arcs: &[u32]) -> Result<Vec<u8>, CertError> {
    if arcs.len() < 2 || arcs[0] > 2 || (arcs[0] < 2 && arcs[1] >= 40) {
        return Err(CertError::InvalidFormat("invalid OID arc prefix"));
    }
    let first = arcs[0]
        .checked_mul(40)
        .and_then(|v| v.checked_add(arcs[1]))
        .ok_or(CertError::InvalidFormat("OID arc overflow"))?;
    let mut body = Vec::with_capacity(arcs.len() * 2);
    push_base128(&mut body, first);
    for &arc in &arcs[2..] {
        push_base128(&mut body, arc);
    }
    Ok(wrap_tlv(TAG_OID, &body))
}

fn push_base128(out: &mut Vec<u8>, mut val: u32) {
    let mut buf = [0u8; 5];
    let mut n = 0usize;
    loop {
        buf[n] = (val & 0x7F) as u8;
        val >>= 7;
        n += 1;
        if val == 0 {
            break;
        }
    }
    for i in (0..n).rev() {
        let byte = if i > 0 { buf[i] | 0x80 } else { buf[i] };
        out.push(byte);
    }
}

pub fn utf8_string(s: &str) -> Vec<u8> {
    wrap_tlv(TAG_UTF8_STRING, s.as_bytes())
}

pub fn bmp_string(s: &str) -> Vec<u8> {
    let mut body = Vec::with_capacity(s.len() * 2);
    for unit in s.encode_utf16() {
        body.extend_from_slice(&unit.to_be_bytes());
    }
    wrap_tlv(TAG_BMP_STRING, &body)
}

pub fn context_explicit(tag_num: u8, inner_der: &[u8]) -> Vec<u8> {
    wrap_tlv(TAG_CONTEXT_CONSTRUCTED_0 | (tag_num & 0x1F), inner_der)
}
