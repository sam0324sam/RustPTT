package se.lublin.mumla.location;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.protobuf.Mumble;

public class HealthSnapshotTest {
    @Test
    public void mapsEveryField() {
        HumlaCoreMetrics m = new HumlaCoreMetrics(
                120_000L, 98_000L, 45_000L, 41_000L, true, 3L, 2L,
                0L, 0L, 0L, 0L, 0L,
                0L, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 0L);
        Mumble.RustpttHealth h = HealthSnapshot.build(64, true, 3600L, m, 120);
        assertEquals(64, h.getBatteryPct());
        assertTrue(h.getCharging());
        assertEquals(3600, h.getUptimeS());
        assertTrue(h.getUsingUdp());
        assertEquals(98, h.getTcpRttMs());
        assertEquals(41, h.getUdpRttMs());
        assertEquals(120, h.getHeartbeatS());
    }

    @Test
    public void heartbeatIsPassedThroughAsIs() {
        Mumble.RustpttHealth h = HealthSnapshot.build(10, false, 1L, HumlaCoreMetrics.EMPTY, 25);
        assertEquals(25, h.getHeartbeatS());
        assertFalse(h.getCharging());
        assertFalse(h.getUsingUdp());
        assertEquals(0, h.getTcpRttMs());
    }
}
