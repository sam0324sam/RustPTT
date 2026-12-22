//! The legacy (Mumble 1.2) UDP packet layout, plus the RustPTT floor datagram.
//!
//! Client → server: `[type<<5 | target][varint seq][varint opus_hdr][opus...][positional?]`
//! Server → client: `[type<<5 | context][varint sender_session][varint seq][varint opus_hdr]...`
//! where `opus_hdr = len | 0x2000 if this is the utterance's last packet`.
//!
//! Every datagram except the unencrypted server-info ping travels inside the per-client OCB2
//! crypto; these functions work on the plaintext.

use crate::varint;

pub const TYPE_PING: u8 = 1;
pub const TYPE_OPUS: u8 = 4;
/// RustPTT floor control: the header byte is `TYPE_FLOOR << 5` (low 5 bits 0), followed by the
/// RustpttFloor protobuf bytes, exactly the body of a TCP [`crate::tcp::RUSTPTT_FLOOR`]
/// message. Both directions.
pub const TYPE_FLOOR: u8 = 5;

/// Target used by clients for normal talking (to the current channel).
pub const TARGET_NORMAL: u8 = 0;
/// Server loopback (echo own voice back).
pub const TARGET_LOOPBACK: u8 = 31;

/// `opus_hdr` bit set on the utterance's last packet.
pub const OPUS_TERMINATOR: u64 = 0x2000;
/// `opus_hdr` bits holding the payload length.
pub const OPUS_LEN_MASK: u64 = 0x1FFF;

/// The 3-bit packet type in the header byte.
pub fn packet_type(packet: &[u8]) -> Option<u8> {
    packet.first().map(|b| b >> 5)
}

/// The 5-bit target (client → server) or context (server → client) in the header byte.
pub fn target(packet: &[u8]) -> Option<u8> {
    packet.first().map(|b| b & 0x1F)
}

/// Header byte for a packet of type `ty` with the 5-bit target or context `low`.
pub const fn header_byte(ty: u8, low: u8) -> u8 {
    (ty << 5) | (low & 0x1F)
}

/// Decodes an `opus_hdr` varint at the start of `buf`: (payload length, terminator, bytes used).
pub fn parse_opus_header(buf: &[u8]) -> Option<(usize, bool, usize)> {
    let (hdr, n) = varint::decode(buf)?;
    Some((
        (hdr & OPUS_LEN_MASK) as usize,
        hdr & OPUS_TERMINATOR != 0,
        n,
    ))
}

/// The `opus_hdr` value for a payload of `len` bytes; `None` if `len` does not fit 13 bits.
pub fn opus_header(len: usize, terminator: bool) -> Option<u64> {
    let len = u64::try_from(len).ok().filter(|&l| l <= OPUS_LEN_MASK)?;
    Some(len | if terminator { OPUS_TERMINATOR } else { 0 })
}

/// Parsed client Opus packet (borrowing the payload).
#[derive(Debug, PartialEq, Eq)]
pub struct OpusPacket<'a> {
    pub target: u8,
    pub seq: u64,
    pub terminator: bool,
    pub opus: &'a [u8],
    /// Anything after the Opus payload (positional audio), forwarded untouched.
    pub trailer: &'a [u8],
}

/// Parses a client → server Opus packet.
pub fn parse_opus(packet: &[u8]) -> Option<OpusPacket<'_>> {
    if packet_type(packet)? != TYPE_OPUS {
        return None;
    }
    let mut pos = 1;
    let (seq, n) = varint::decode(&packet[pos..])?;
    pos += n;
    let (len, terminator, n) = parse_opus_header(&packet[pos..])?;
    pos += n;
    let opus = packet.get(pos..pos + len)?;
    Some(OpusPacket {
        target: target(packet)?,
        seq,
        terminator,
        opus,
        trailer: &packet[pos + len..],
    })
}

/// The header of a server → client voice packet.
#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub struct RelayedHeader {
    pub packet_type: u8,
    pub context: u8,
    pub session: u32,
    pub seq: u64,
    /// Offset of the `opus_hdr` varint (the start of what the mixer takes).
    pub payload_offset: usize,
}

/// Parses the header of a server → client voice packet: type, context, sender session and
/// sequence. The Opus header and payload start at `payload_offset`.
pub fn parse_relayed(packet: &[u8]) -> Option<RelayedHeader> {
    let first = *packet.first()?;
    let (session, n1) = varint::decode(packet.get(1..)?)?;
    let (seq, n2) = varint::decode(packet.get(1 + n1..)?)?;
    Some(RelayedHeader {
        packet_type: first >> 5,
        context: first & 0x1F,
        session: u32::try_from(session).ok()?,
        seq,
        payload_offset: 1 + n1 + n2,
    })
}

/// Writes a client → server Opus packet into `out` without allocating; returns its length, or
/// `None` if `out` is too short or `opus` too long for 13 bits.
pub fn build_opus_into(
    target: u8,
    seq: u64,
    opus: &[u8],
    terminator: bool,
    out: &mut [u8],
) -> Option<usize> {
    let hdr = opus_header(opus.len(), terminator)?;
    *out.first_mut()? = header_byte(TYPE_OPUS, target);
    let mut pos = 1;
    pos += varint::encode_into(seq, out.get_mut(pos..)?)?;
    pos += varint::encode_into(hdr, out.get_mut(pos..)?)?;
    out.get_mut(pos..pos + opus.len())?.copy_from_slice(opus);
    Some(pos + opus.len())
}

/// Builds a client → server Opus packet. `opus` must fit 13 bits (any real Opus packet does).
pub fn build_opus(target: u8, seq: u64, opus: &[u8], terminator: bool) -> Vec<u8> {
    let mut out = vec![0u8; opus.len() + 1 + 2 * varint::MAX_LEN];
    let n = build_opus_into(target, seq, opus, terminator, &mut out)
        .expect("Opus payload longer than 13 bits");
    out.truncate(n);
    out
}

/// Builds the packet sent to receivers: header byte with the outgoing context, the sender's
/// session, then the client's packet body (everything after its header byte) unchanged.
pub fn relay(packet: &[u8], context: u8, sender_session: u32) -> Vec<u8> {
    let ty = packet[0] >> 5;
    let mut out = Vec::with_capacity(packet.len() + 5);
    out.push(header_byte(ty, context));
    varint::encode(u64::from(sender_session), &mut out);
    out.extend_from_slice(&packet[1..]);
    out
}

/// The client packet `p` with its Opus payload replaced (denoised); target, sequence number,
/// terminator flag and positional trailer are kept.
pub fn replace_opus(p: &OpusPacket<'_>, opus: &[u8]) -> Vec<u8> {
    let mut out = build_opus(p.target, p.seq, opus, p.terminator);
    out.extend_from_slice(p.trailer);
    out
}

/// A floor datagram carrying the RustpttFloor protobuf `body`.
pub fn floor_datagram(body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 1);
    out.push(header_byte(TYPE_FLOOR, 0));
    out.extend_from_slice(body);
    out
}

/// The RustpttFloor protobuf body of a floor datagram.
pub fn floor_body(packet: &[u8]) -> Option<&[u8]> {
    (packet_type(packet)? == TYPE_FLOOR).then(|| &packet[1..])
}

/// Length of the legacy unencrypted server-info ping request.
pub const INFO_PING_LEN: usize = 12;

/// Whether `req` is a legacy unencrypted server-info ping: 12 bytes, `[0u32][ident u64]`.
/// Cheap enough to check on every datagram before anything else.
pub fn is_info_ping(req: &[u8]) -> bool {
    req.len() == INFO_PING_LEN && req[..4] == [0, 0, 0, 0]
}

/// Reply to a server-info ping (server lists and the Docker healthcheck): 24 bytes
/// `[version u32][ident u64][users u32][max_users u32][bandwidth u32]`, all big-endian.
pub fn info_ping_reply(
    req: &[u8],
    version: u32,
    users: u32,
    max_users: u32,
    bandwidth: u32,
) -> Option<[u8; 24]> {
    if !is_info_ping(req) {
        return None;
    }
    let mut out = [0u8; 24];
    out[..4].copy_from_slice(&version.to_be_bytes());
    out[4..12].copy_from_slice(&req[4..12]);
    out[12..16].copy_from_slice(&users.to_be_bytes());
    out[16..20].copy_from_slice(&max_users.to_be_bytes());
    out[20..24].copy_from_slice(&bandwidth.to_be_bytes());
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opus_roundtrip_and_relay() {
        let pkt = build_opus(0, 1234, &[1, 2, 3, 4, 5], true);
        let p = parse_opus(&pkt).unwrap();
        assert_eq!(
            (p.target, p.seq, p.terminator, p.opus),
            (0, 1234, true, &[1u8, 2, 3, 4, 5][..])
        );

        let out = relay(&pkt, 0, 300);
        assert_eq!(out[0], TYPE_OPUS << 5);
        let h = parse_relayed(&out).unwrap();
        assert_eq!(
            (h.packet_type, h.context, h.session, h.seq),
            (TYPE_OPUS, 0, 300, 1234)
        );
        let (len, term, n) = parse_opus_header(&out[h.payload_offset..]).unwrap();
        assert_eq!((len, term), (5, true));
        assert_eq!(&out[h.payload_offset + n..], &[1, 2, 3, 4, 5]);
    }

    #[test]
    fn client_packet_bytes_are_pinned() {
        // The layout both ends must agree on, byte for byte.
        let mut out = [0u8; 16];
        let n = build_opus_into(3, 300, &[1, 2, 3], false, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x83, 0x81, 0x2C, 0x03, 1, 2, 3]);
        let n = build_opus_into(0x3F, 0, &[9], true, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x9F, 0x00, 0xA0, 0x01, 9]);
        let n = build_opus_into(0, 5, &[], true, &mut out).unwrap();
        assert_eq!(&out[..n], &[0x80, 0x05, 0xA0, 0x00]);
        assert!(build_opus_into(0, 0, &[1, 2, 3], false, &mut out[..4]).is_none());
        assert!(build_opus_into(0, 0, &[0; 0x2000], false, &mut [0u8; 0x3000]).is_none());
        assert_eq!(
            build_opus(3, 300, &[1, 2, 3], false),
            &[0x83, 0x81, 0x2C, 0x03, 1, 2, 3]
        );
    }

    #[test]
    fn empty_terminator_packet_parses() {
        let pkt = build_opus(0, 7, &[], true);
        let p = parse_opus(&pkt).unwrap();
        assert!(p.terminator);
        assert!(p.opus.is_empty());
    }

    #[test]
    fn replace_opus_keeps_header_flags_and_trailer() {
        let mut pkt = build_opus(0, 300, &[9; 20], true);
        pkt.extend_from_slice(&[7, 7, 7]); // positional trailer
        let p = parse_opus(&pkt).unwrap();
        let out = replace_opus(&p, &[1, 2, 3]);
        let q = parse_opus(&out).unwrap();
        assert_eq!((q.target, q.seq, q.terminator), (0, 300, true));
        assert_eq!((q.opus, q.trailer), (&[1u8, 2, 3][..], &[7u8, 7, 7][..]));
    }

    #[test]
    fn truncated_packet_rejected() {
        let mut pkt = build_opus(0, 7, &[9; 20], false);
        pkt.truncate(pkt.len() - 1);
        assert!(parse_opus(&pkt).is_none());
        assert!(parse_relayed(&[0x80, 0x81]).is_none());
    }

    #[test]
    fn floor_datagram_roundtrip() {
        let d = floor_datagram(&[1, 2, 3]);
        assert_eq!(d[0], 0xA0);
        assert_eq!(floor_body(&d), Some(&[1u8, 2, 3][..]));
        assert_eq!(floor_body(&[0x80, 1]), None);
    }

    #[test]
    fn info_ping() {
        let mut req = [0u8; 12];
        req[4..].copy_from_slice(&42u64.to_be_bytes());
        assert!(is_info_ping(&req));
        let r = info_ping_reply(&req, 0x010205, 3, 100, 72000).unwrap();
        assert_eq!(&r[4..12], &42u64.to_be_bytes());
        assert_eq!(u32::from_be_bytes(r[12..16].try_into().unwrap()), 3);
        assert!(info_ping_reply(&[1; 12], 0, 0, 0, 0).is_none());
        assert!(!is_info_ping(&[0; 13]));
    }

    #[test]
    fn parse_opus_rejects_a_megabyte_of_negation_prefixes() {
        let mut p = vec![0x80u8]; // type Opus, target 0
        p.extend(std::iter::repeat_n(0xF8, 1 << 20));
        assert!(parse_opus(&p).is_none());
    }
}

#[cfg(test)]
/// Cases carried over from the server's own copy of this module.
mod server_cases {
    use super::*;

    #[test]
    fn opus_roundtrip_and_relay() {
        let pkt = build_opus(0, 1234, &[1, 2, 3, 4, 5], true);
        let p = parse_opus(&pkt).unwrap();
        assert_eq!(
            (p.target, p.seq, p.terminator, p.opus),
            (0, 1234, true, &[1u8, 2, 3, 4, 5][..])
        );

        let out = relay(&pkt, 0, 300);
        assert_eq!(out[0], TYPE_OPUS << 5);
        let (session, n) = varint::decode(&out[1..]).unwrap();
        assert_eq!(session, 300);
        assert_eq!(&out[1 + n..], &pkt[1..]);
    }

    #[test]
    fn empty_terminator_packet_parses() {
        let pkt = build_opus(0, 7, &[], true);
        let p = parse_opus(&pkt).unwrap();
        assert!(p.terminator);
        assert!(p.opus.is_empty());
    }

    #[test]
    fn replace_opus_keeps_header_flags_and_trailer() {
        let mut pkt = build_opus(0, 300, &[9; 20], true);
        pkt.extend_from_slice(&[7, 7, 7]); // positional trailer
        let p = parse_opus(&pkt).unwrap();
        let out = replace_opus(&p, &[1, 2, 3]);
        let q = parse_opus(&out).unwrap();
        assert_eq!((q.target, q.seq, q.terminator), (0, 300, true));
        assert_eq!((q.opus, q.trailer), (&[1u8, 2, 3][..], &[7u8, 7, 7][..]));
    }

    #[test]
    fn truncated_packet_rejected() {
        let mut pkt = build_opus(0, 7, &[9; 20], false);
        pkt.truncate(pkt.len() - 1);
        assert!(parse_opus(&pkt).is_none());
    }

    #[test]
    fn info_ping() {
        let mut req = [0u8; 12];
        req[4..].copy_from_slice(&42u64.to_be_bytes());
        let r = info_ping_reply(&req, 0x010205, 3, 100, 72000).unwrap();
        assert_eq!(&r[4..12], &42u64.to_be_bytes());
        assert_eq!(u32::from_be_bytes(r[12..16].try_into().unwrap()), 3);
        assert!(info_ping_reply(&[1; 12], 0, 0, 0, 0).is_none());
    }

    #[test]
    fn parse_opus_rejects_a_megabyte_of_negation_prefixes() {
        let mut p = vec![0x80u8]; // type Opus, target 0
        p.extend(std::iter::repeat_n(0xF8, 1 << 20));
        assert!(parse_opus(&p).is_none());
    }
}
