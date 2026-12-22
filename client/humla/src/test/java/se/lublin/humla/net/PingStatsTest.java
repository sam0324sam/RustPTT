package se.lublin.humla.net;

import org.junit.Test;

import se.lublin.humla.protobuf.Mumble;

import static org.junit.Assert.assertEquals;

public class PingStatsTest {

    @Test
    public void firstSampleSeedsTheAverageWithZeroVariance() {
        PingStats stats = new PingStats();
        stats.recordTcpRtt(40_000L);

        assertEquals(40_000L, stats.lastTcpRttUs());
        assertEquals(40_000L, stats.tcpRttAvgUs());
        Mumble.Ping ping = fill(stats);
        assertEquals(40.0f, ping.getTcpPingAvg(), 0.0f);
        assertEquals(0.0f, ping.getTcpPingVar(), 0.0f);
        assertEquals(1, ping.getTcpPackets());
    }

    @Test
    public void laterSamplesMoveTheAverageByAnEighth() {
        PingStats stats = new PingStats();
        stats.recordUdpRtt(80_000L);
        stats.recordUdpRtt(16_000L);

        // avg = (80000 * 7 + 16000) / 8; var = (0 * 7 + |16000 - 80000|) / 8
        assertEquals(72_000L, stats.udpRttAvgUs());
        assertEquals(16_000L, stats.lastUdpRttUs());
        Mumble.Ping ping = fill(stats);
        assertEquals(72.0f, ping.getUdpPingAvg(), 0.0f);
        assertEquals(8.0f, ping.getUdpPingVar(), 0.0f);
        assertEquals(2, ping.getUdpPackets());
    }

    @Test
    public void tcpAndUdpAreTrackedSeparately() {
        PingStats stats = new PingStats();
        stats.recordTcpRtt(10_000L);
        stats.recordUdpRtt(30_000L);
        stats.recordUdpRtt(30_000L);

        Mumble.Ping ping = fill(stats);
        assertEquals(1, ping.getTcpPackets());
        assertEquals(2, ping.getUdpPackets());
        assertEquals(10.0f, ping.getTcpPingAvg(), 0.0f);
        assertEquals(30.0f, ping.getUdpPingAvg(), 0.0f);
        assertEquals(10_000L, stats.lastTcpRttUs());
        assertEquals(30_000L, stats.lastUdpRttUs());
    }

    @Test
    public void emptyStatsReportZeros() {
        Mumble.Ping ping = fill(new PingStats());
        assertEquals(0, ping.getTcpPackets());
        assertEquals(0, ping.getUdpPackets());
        assertEquals(0.0f, ping.getTcpPingAvg(), 0.0f);
        assertEquals(0.0f, ping.getUdpPingAvg(), 0.0f);
    }

    private static Mumble.Ping fill(PingStats stats) {
        Mumble.Ping.Builder pb = Mumble.Ping.newBuilder().setTimestamp(1L);
        stats.fillPing(pb);
        return pb.build();
    }
}
