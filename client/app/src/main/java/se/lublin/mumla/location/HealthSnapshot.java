package se.lublin.mumla.location;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.protobuf.Mumble;

/** Builds the device health message that rides on the TCP heartbeat. Pure, no Android APIs. */
public final class HealthSnapshot {
    private HealthSnapshot() {
    }

    /**
     * Field mapping: battery/charging/uptime/heartbeat come from the arguments; using_udp,
     * tcp_rtt_ms and udp_rtt_ms from {@code m} (smoothed RTT averages, microseconds to ms).
     * ptt_latency_ms and reconnects are not part of {@link HumlaCoreMetrics}; callers that have
     * them can set them on the returned message via toBuilder().
     */
    public static Mumble.RustpttHealth build(int batteryPct, boolean charging, long uptimeS,
                                             HumlaCoreMetrics m, int heartbeatS) {
        HumlaCoreMetrics metrics = m != null ? m : HumlaCoreMetrics.EMPTY;
        return Mumble.RustpttHealth.newBuilder()
                .setBatteryPct(Math.max(0, batteryPct))
                .setCharging(charging)
                .setUptimeS((int) Math.max(0L, Math.min(uptimeS, Integer.MAX_VALUE)))
                .setUsingUdp(metrics.usingUdp)
                .setTcpRttMs(toMs(metrics.tcpRttAvgUs))
                .setUdpRttMs(toMs(metrics.udpRttAvgUs))
                .setHeartbeatS(heartbeatS)
                .build();
    }

    private static int toMs(long us) {
        return (int) Math.max(0L, Math.min(us / 1000L, Integer.MAX_VALUE));
    }
}
