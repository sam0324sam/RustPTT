//! Keepalive numbers, the UDP ping codec and the ping round-trip statistics, ported unchanged
//! from the Java client (`HumlaConnection` constants, `UdpPingCodec`, `PingStats`).

use rustptt_wire::{udp, varint};

use crate::proto::Ping;

/// Wi-Fi: clears Qualcomm's 15 s Wi-Fi active-tail timer.
pub const PING_INTERVAL_WIFI_S: u32 = 45;
/// Cellular: preserves carrier 4G UDP NAT mappings (~30 s) while allowing RRC_IDLE sleep.
pub const PING_INTERVAL_CELLULAR_S: u32 = 25;
/// Cellular TCP standby: only the carrier's TCP CGNAT mapping has to survive.
pub const PING_INTERVAL_CELLULAR_TCP_STANDBY_S: u32 = 120;
pub const MIN_PING_INTERVAL_S: u32 = 10;
/// Learned cellular standby intervals are further capped by the server timeout (Java side).
pub const MAX_PING_INTERVAL_S: u32 = 600;
/// Missed TCP pongs in a row that end the connection (PING_TIMEOUT).
pub const MAX_MISSED_TCP_PINGS: u32 = 2;
/// A keepalive ping's pong must arrive within this (measured: up to 0.4 s on 4G).
pub const PONG_TIMEOUT_MS: u64 = 10_000;
/// After that, the ping is repeated this often, each with [`PONG_RETRY_TIMEOUT_MS`], before the
/// link ends with PING_TIMEOUT: 20 s after the first ping. A healthy link never sends these.
pub const PONG_RETRIES: u32 = 2;
pub const PONG_RETRY_TIMEOUT_MS: u64 = 5_000;
/// Return to cellular TCP standby after this long with no TX/RX voice activity.
pub const VOICE_UDP_IDLE_TIMEOUT_S: u64 = 10;
/// After a network switch, a TCP pong must arrive within this or the link reconnects.
pub const NETWORK_PROBE_TIMEOUT_MS: u64 = 3_000;
/// TCP connect timeout.
pub const CONNECT_TIMEOUT_MS: u64 = 10_000;
/// The whole TLS handshake, once TCP is connected.
pub const HANDSHAKE_TIMEOUT_MS: u64 = 10_000;
/// From the start of the connect (DNS included) to ServerSync. The keepalive timeouts, minutes
/// long on a learned cellular interval, apply only after it.
pub const LOGIN_TIMEOUT_MS: u64 = 15_000;
/// Largest TCP frame accepted from the server.
pub const MAX_FRAME_LEN: usize = 8 * 1024 * 1024;

pub fn clamp_ping_interval_s(seconds: u32) -> u32 {
    seconds.clamp(MIN_PING_INTERVAL_S, MAX_PING_INTERVAL_S)
}

/// TCP read timeout for a ping interval: two intervals plus 10 s, at least 15 s.
pub fn tcp_read_timeout_ms(ping_interval_s: u32) -> u64 {
    (u64::from(ping_interval_s) * 2 * 1000 + 10_000).max(15_000)
}

/// A UDP ping: the header byte (type 1) and the timestamp as a Mumble varint (<= 9 bytes, as
/// Mumble 1.5+ requires).
pub fn encode_udp_ping(timestamp_us: u64) -> ([u8; 10], usize) {
    let mut buf = [0u8; 10];
    buf[0] = udp::header_byte(udp::TYPE_PING, 0);
    let n = varint::encode_into(timestamp_us.min(i64::MAX as u64), &mut buf[1..]).unwrap_or(0);
    (buf, 1 + n)
}

/// The timestamp of a received UDP ping, or None if the packet is malformed.
pub fn decode_udp_ping(packet: &[u8]) -> Option<u64> {
    if packet.len() < 2 {
        return None;
    }
    let (v, _) = varint::decode_i64(&packet[1..])?;
    u64::try_from(v).ok()
}

/// Ping round-trip statistics: the latest TCP and UDP round trip, their 1/8 exponential moving
/// average and mean deviation, and the pong counts, reported back to the server in every Ping.
#[derive(Debug, Default, Clone)]
pub struct PingStats {
    last_udp_us: u64,
    last_tcp_us: u64,
    tcp_avg_us: u64,
    tcp_var_us: u64,
    udp_avg_us: u64,
    udp_var_us: u64,
    tcp_count: u32,
    udp_count: u32,
}

impl PingStats {
    pub fn record_tcp_rtt(&mut self, rtt_us: u64) {
        self.last_tcp_us = rtt_us;
        self.tcp_count = self.tcp_count.wrapping_add(1);
        Self::update(&mut self.tcp_avg_us, &mut self.tcp_var_us, rtt_us);
    }

    pub fn record_udp_rtt(&mut self, rtt_us: u64) {
        self.last_udp_us = rtt_us;
        self.udp_count = self.udp_count.wrapping_add(1);
        Self::update(&mut self.udp_avg_us, &mut self.udp_var_us, rtt_us);
    }

    /// Copies the statistics into an outgoing Ping (milliseconds for the averages).
    pub fn fill_ping(&self, p: &mut Ping) {
        p.udp_packets = Some(self.udp_count);
        p.tcp_packets = Some(self.tcp_count);
        p.udp_ping_avg = Some(self.udp_avg_us as f32 / 1000.0);
        p.udp_ping_var = Some(self.udp_var_us as f32 / 1000.0);
        p.tcp_ping_avg = Some(self.tcp_avg_us as f32 / 1000.0);
        p.tcp_ping_var = Some(self.tcp_var_us as f32 / 1000.0);
    }

    pub fn last_tcp_rtt_us(&self) -> u64 {
        self.last_tcp_us
    }

    pub fn last_udp_rtt_us(&self) -> u64 {
        self.last_udp_us
    }

    pub fn tcp_rtt_avg_us(&self) -> u64 {
        self.tcp_avg_us
    }

    pub fn udp_rtt_avg_us(&self) -> u64 {
        self.udp_avg_us
    }

    fn update(avg: &mut u64, var: &mut u64, sample: u64) {
        if *avg == 0 {
            *avg = sample;
            *var = 0;
            return;
        }
        let prev = *avg;
        *avg = (prev * 7 + sample) / 8;
        *var = (*var * 7 + sample.abs_diff(prev)) / 8;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn udp_ping_varint_round_trips_and_fits_mumble17_limit() {
        for ts in [
            0u64,
            1,
            127,
            128,
            16_383,
            16_384,
            2_097_151,
            268_435_455,
            1_000_000_000,
            10_000_000_000,
            i64::MAX as u64,
        ] {
            let (buf, len) = encode_udp_ping(ts);
            assert!((2..=10).contains(&len), "len {len}");
            assert_eq!(buf[0], 0x20, "header byte must be UDPPing");
            assert_eq!(decode_udp_ping(&buf[..len]), Some(ts), "ts {ts}");
        }
    }

    #[test]
    fn decode_udp_ping_timestamp_rejects_malformed_packets() {
        assert_eq!(decode_udp_ping(&[]), None);
        assert_eq!(decode_udp_ping(&[0x20]), None);
        assert_eq!(decode_udp_ping(&[0x20, 0x80]), None);
    }

    fn fill(stats: &PingStats) -> Ping {
        let mut p = Ping {
            timestamp: Some(1),
            ..Default::default()
        };
        stats.fill_ping(&mut p);
        p
    }

    #[test]
    fn first_sample_seeds_the_average_with_zero_variance() {
        let mut s = PingStats::default();
        s.record_tcp_rtt(40_000);
        assert_eq!(s.last_tcp_rtt_us(), 40_000);
        assert_eq!(s.tcp_rtt_avg_us(), 40_000);
        let p = fill(&s);
        assert_eq!(p.tcp_ping_avg, Some(40.0));
        assert_eq!(p.tcp_ping_var, Some(0.0));
        assert_eq!(p.tcp_packets, Some(1));
    }

    #[test]
    fn later_samples_move_the_average_by_an_eighth() {
        let mut s = PingStats::default();
        s.record_udp_rtt(80_000);
        s.record_udp_rtt(16_000);
        assert_eq!(s.udp_rtt_avg_us(), 72_000);
        assert_eq!(s.last_udp_rtt_us(), 16_000);
        let p = fill(&s);
        assert_eq!(p.udp_ping_avg, Some(72.0));
        assert_eq!(p.udp_ping_var, Some(8.0));
        assert_eq!(p.udp_packets, Some(2));
    }

    #[test]
    fn tcp_and_udp_are_tracked_separately() {
        let mut s = PingStats::default();
        s.record_tcp_rtt(10_000);
        s.record_udp_rtt(30_000);
        s.record_udp_rtt(30_000);
        let p = fill(&s);
        assert_eq!(p.tcp_packets, Some(1));
        assert_eq!(p.udp_packets, Some(2));
        assert_eq!(p.tcp_ping_avg, Some(10.0));
        assert_eq!(p.udp_ping_avg, Some(30.0));
        assert_eq!(s.last_tcp_rtt_us(), 10_000);
        assert_eq!(s.last_udp_rtt_us(), 30_000);
    }

    #[test]
    fn empty_stats_report_zeros() {
        let p = fill(&PingStats::default());
        assert_eq!(p.tcp_packets, Some(0));
        assert_eq!(p.udp_packets, Some(0));
        assert_eq!(p.tcp_ping_avg, Some(0.0));
        assert_eq!(p.udp_ping_avg, Some(0.0));
    }

    #[test]
    fn ping_interval_clamp_and_read_timeout() {
        assert_eq!(clamp_ping_interval_s(5), 10);
        assert_eq!(clamp_ping_interval_s(45), 45);
        assert_eq!(clamp_ping_interval_s(900), 600);
        assert_eq!(tcp_read_timeout_ms(25), 60_000);
        assert_eq!(tcp_read_timeout_ms(120), 250_000);
        assert_eq!(tcp_read_timeout_ms(1), 15_000);
    }
}
