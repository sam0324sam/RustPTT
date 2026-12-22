//! Mumble's variable-length integer encoding used in legacy (1.2) UDP voice packets.
//! This is not the protobuf varint: the prefix bits of the first byte give the length.
//!
//! | first byte  | length | value                                   |
//! |-------------|--------|-----------------------------------------|
//! | `0xxxxxxx`  | 1      | 7 bits                                  |
//! | `10xxxxxx`  | 2      | 14 bits                                 |
//! | `110xxxxx`  | 3      | 21 bits                                 |
//! | `1110xxxx`  | 4      | 28 bits                                 |
//! | `11110000`  | 5      | 32 bits that follow                     |
//! | `11110100`  | 9      | 64 bits that follow                     |
//! | `111110__`  | 1 + n  | bitwise NOT of the varint that follows  |
//! | `111111xx`  | 1      | bitwise NOT of the 2 bits `xx`          |

/// Largest encoding [`encode_into`] writes.
pub const MAX_LEN: usize = 9;

/// Decodes a varint from the start of `buf`; returns (value, bytes consumed).
/// A negation prefix (`0xF8`) may appear at most once; nested prefixes are rejected so hostile
/// input cannot drive recursion. Negative values come back as their two's-complement bits.
pub fn decode(buf: &[u8]) -> Option<(u64, usize)> {
    if *buf.first()? & 0xFC == 0xF8 {
        let (v, n) = decode_plain(&buf[1..])?;
        Some((!v, n + 1))
    } else {
        decode_plain(buf)
    }
}

/// [`decode`] as a signed value: sessions and sequence numbers are non-negative, a negated
/// varint is negative.
pub fn decode_i64(buf: &[u8]) -> Option<(i64, usize)> {
    decode(buf).map(|(v, n)| (v as i64, n))
}

/// Decodes one varint; a negation prefix is not accepted here.
fn decode_plain(buf: &[u8]) -> Option<(u64, usize)> {
    let b0 = u64::from(*buf.first()?);
    let take = |n: usize| -> Option<u64> {
        let bytes = buf.get(1..1 + n)?;
        Some(bytes.iter().fold(0u64, |acc, &b| (acc << 8) | u64::from(b)))
    };
    if b0 & 0x80 == 0 {
        Some((b0 & 0x7F, 1))
    } else if b0 & 0xC0 == 0x80 {
        Some(((b0 & 0x3F) << 8 | take(1)?, 2))
    } else if b0 & 0xF0 == 0xF0 {
        match b0 & 0xFC {
            0xF0 => Some((take(4)?, 5)),
            0xF4 => Some((take(8)?, 9)),
            0xF8 => None,
            _ => Some((!(b0 & 0x03), 1)),
        }
    } else if b0 & 0xE0 == 0xE0 {
        Some(((b0 & 0x0F) << 24 | take(3)?, 4))
    } else {
        // 0xC0 prefix
        Some(((b0 & 0x1F) << 16 | take(2)?, 3))
    }
}

/// Writes the encoding of the non-negative `v` at the start of `out` without allocating;
/// returns the bytes written, or `None` if `out` is too short.
pub fn encode_into(v: u64, out: &mut [u8]) -> Option<usize> {
    let mut buf = [0u8; MAX_LEN];
    let n = if v < 0x80 {
        buf[0] = v as u8;
        1
    } else if v < 0x4000 {
        buf[..2].copy_from_slice(&[(v >> 8) as u8 | 0x80, v as u8]);
        2
    } else if v < 0x20_0000 {
        buf[..3].copy_from_slice(&[(v >> 16) as u8 | 0xC0, (v >> 8) as u8, v as u8]);
        3
    } else if v < 0x1000_0000 {
        buf[..4].copy_from_slice(&[
            (v >> 24) as u8 | 0xE0,
            (v >> 16) as u8,
            (v >> 8) as u8,
            v as u8,
        ]);
        4
    } else if v < 0x1_0000_0000 {
        buf[0] = 0xF0;
        buf[1..5].copy_from_slice(&(v as u32).to_be_bytes());
        5
    } else {
        buf[0] = 0xF4;
        buf[1..9].copy_from_slice(&v.to_be_bytes());
        9
    };
    out.get_mut(..n)?.copy_from_slice(&buf[..n]);
    Some(n)
}

/// Appends the encoding of the non-negative `v` to `out`.
pub fn encode(v: u64, out: &mut Vec<u8>) {
    let mut buf = [0u8; MAX_LEN];
    let n = encode_into(v, &mut buf).unwrap_or(0);
    out.extend_from_slice(&buf[..n]);
}

#[cfg(test)]
mod tests {
    use super::*;

    const BOUNDARIES: [u64; 13] = [
        0,
        1,
        0x7F,
        0x80,
        0x3FFF,
        0x4000,
        0x1F_FFFF,
        0x20_0000,
        0xFFF_FFFF,
        0x1000_0000,
        0xFFFF_FFFF,
        0x1_0000_0000,
        u64::MAX >> 1,
    ];

    #[test]
    fn roundtrip_boundaries() {
        for v in BOUNDARIES {
            let mut buf = Vec::new();
            encode(v, &mut buf);
            assert_eq!(decode(&buf), Some((v, buf.len())), "value {v:#x}");
        }
    }

    #[test]
    fn encode_into_matches_encode_and_refuses_a_short_buffer() {
        for v in BOUNDARIES {
            let mut vec = Vec::new();
            encode(v, &mut vec);
            let mut buf = [0u8; MAX_LEN];
            let n = encode_into(v, &mut buf).unwrap();
            assert_eq!(&buf[..n], &vec[..]);
            assert!(encode_into(v, &mut buf[..n - 1]).is_none());
        }
    }

    #[test]
    fn known_encodings() {
        let mut b = Vec::new();
        encode(0x2000 | 50, &mut b); // Opus terminator + 50 bytes
        assert_eq!(b, [0xA0, 0x32]);
        b.clear();
        encode(300, &mut b);
        assert_eq!(b, [0x81, 0x2C]);
        assert_eq!(decode(&[0xFC]), Some((!0u64, 1))); // -1
        assert_eq!(decode_i64(&[0xFD]), Some((-2, 1)));
        assert_eq!(decode(&[0x80]), None); // truncated
        assert_eq!(decode(&[]), None);
    }

    #[test]
    fn long_negation_prefix_run_is_rejected() {
        assert_eq!(decode(&vec![0xF8u8; 1 << 20]), None);
    }

    #[test]
    fn single_negation_prefix_decodes() {
        let mut b = vec![0xF8];
        encode(5, &mut b);
        assert_eq!(decode(&b), Some((!5u64, 2)));
        assert_eq!(decode_i64(&b), Some((!5i64, 2)));
        assert_eq!(decode(&[0xF8, 0xFC]), Some((0, 2)));
    }

    #[test]
    fn double_negation_prefix_is_rejected() {
        assert_eq!(decode(&[0xF8, 0xF8, 0x05]), None);
    }
}

#[cfg(test)]
/// Cases carried over from the server's own copy of this module.
mod server_cases {
    use super::*;

    #[test]
    fn roundtrip_boundaries() {
        for v in [
            0u64,
            1,
            0x7F,
            0x80,
            0x3FFF,
            0x4000,
            0x1F_FFFF,
            0x20_0000,
            0xFFF_FFFF,
            0x1000_0000,
            0xFFFF_FFFF,
            0x1_0000_0000,
            u64::MAX >> 1,
        ] {
            let mut buf = Vec::new();
            encode(v, &mut buf);
            assert_eq!(decode(&buf), Some((v, buf.len())), "value {v:#x}");
        }
    }

    #[test]
    fn known_encodings() {
        let mut b = Vec::new();
        encode(0x2000 | 50, &mut b); // Opus terminator + 50 bytes
        assert_eq!(b, [0xA0, 0x32]);
        assert_eq!(decode(&[0xFC]), Some((!0u64, 1))); // -1
        assert_eq!(decode(&[0x80]), None); // truncated
    }

    #[test]
    fn long_negation_prefix_run_is_rejected() {
        assert_eq!(decode(&vec![0xF8u8; 1 << 20]), None);
    }

    #[test]
    fn single_negation_prefix_decodes() {
        let mut b = vec![0xF8];
        encode(5, &mut b);
        assert_eq!(decode(&b), Some((!5u64, 2)));
        assert_eq!(decode(&[0xF8, 0xFC]), Some((0, 2)));
    }

    #[test]
    fn double_negation_prefix_is_rejected() {
        assert_eq!(decode(&[0xF8, 0xF8, 0x05]), None);
    }
}
