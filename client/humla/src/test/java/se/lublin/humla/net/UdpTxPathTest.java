package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UdpTxPathTest {
    private static final long NONE = -1L;

    /** Ages a datagram that arrived at {@code rxAtMs}, seen at {@code nowMs}. */
    private static long age(long nowMs, long rxAtMs) {
        return nowMs - rxAtMs;
    }

    @Test
    public void pressStartsOnUdpOnlyWhenADatagramArrivedWithinFiveSeconds() {
        UdpTxPath p = new UdpTxPath();
        assertTrue(p.onPress(10_000, 5_000));
        assertFalse(p.onPress(20_000, 5_001));
        assertFalse(p.onPress(30_000, NONE));
    }

    @Test
    public void blockedUdpSendsTheWholeSpurtOverTheTunnel() {
        // The field case: UDP blocked, last pong 40 s ago, a 4.2 s spurt.
        UdpTxPath p = new UdpTxPath();
        long press = 100_000;
        long lastRx = press - 40_000;
        assertFalse(p.onPress(press, age(press, lastRx)));
        int pings = 0;
        for (long t = press + 300; t < press + 4_500; t += 20) {
            assertFalse("packet at +" + (t - press), p.useUdp(t, age(t, lastRx)));
            if (p.pingDue(t)) {
                pings++; // no pong comes back while UDP is blocked
            }
        }
        assertEquals("one ping a second on the tunnel too", 4, pings);
    }

    @Test
    public void unblockedUdpBringsATunnelSpurtBackWithinTheSameSpurt() {
        // UDP dies mid-spurt, the spurt moves to the tunnel, then UDP comes back.
        UdpTxPath p = new UdpTxPath();
        long press = 100_000;
        long lastRx = press - 100;
        long unblockAt = press + 6_000;
        long pongLands = -1;
        assertTrue(p.onPress(press, age(press, lastRx)));
        boolean wentToTunnel = false;
        long backOnUdpAt = -1;
        for (long t = press + 20; t < press + 10_000; t += 20) {
            if (pongLands >= 0 && t >= pongLands) {
                lastRx = pongLands;
                pongLands = -1;
            }
            if (p.pingDue(t) && t >= unblockAt) {
                pongLands = t + 80;
            }
            boolean udp = p.useUdp(t, age(t, lastRx));
            if (!udp) {
                wentToTunnel = true;
            } else if (wentToTunnel && backOnUdpAt < 0) {
                backOnUdpAt = t;
            }
        }
        assertTrue(wentToTunnel);
        assertTrue("back on UDP at " + backOnUdpAt, backOnUdpAt > unblockAt
                && backOnUdpAt <= unblockAt + UdpTxPath.PING_INTERVAL_MS + 100);
    }

    @Test
    public void thePressPingsPongMovesATunnelSpurtToUdp() {
        UdpTxPath p = new UdpTxPath();
        long press = 100_000;
        long oldRx = press - 40_000;
        assertFalse(p.onPress(press, age(press, oldRx)));
        assertFalse(p.useUdp(press + 20, age(press + 20, oldRx)));
        long pong = press + 60;
        assertTrue(p.useUdp(press + 80, age(press + 80, pong)));
        assertEquals(UdpTxPath.Switch.TO_UDP, p.lastSwitch());
        assertTrue(p.useUdp(press + 100, age(press + 100, pong)));
        assertEquals(UdpTxPath.Switch.NONE, p.lastSwitch());
    }

    @Test
    public void aDatagramFromBeforeTheSwitchDoesNotCountAsThePong() {
        UdpTxPath p = new UdpTxPath();
        long press = 100_000;
        long rx = press - 6_000; // stale at the press
        assertFalse(p.onPress(press, age(press, rx)));
        assertFalse(p.useUdp(press + 500, age(press + 500, rx)));
    }

    @Test
    public void udpFallsBackToTheTunnelAfterTwoSecondsWithoutADatagram() {
        UdpTxPath p = new UdpTxPath();
        long press = 100_000;
        long rx = press - 100;
        assertTrue(p.onPress(press, age(press, rx)));
        assertTrue(p.useUdp(rx + 2_000, 2_000));
        assertFalse(p.useUdp(rx + 2_001, 2_001));
        assertEquals(UdpTxPath.Switch.TO_TUNNEL, p.lastSwitch());
        // Back on UDP as soon as a datagram arrives after the switch.
        long late = rx + 2_300;
        assertTrue(p.useUdp(late + 10, 10));
        assertEquals(UdpTxPath.Switch.TO_UDP, p.lastSwitch());
    }

    @Test
    public void onUdpAPingGoesOutEverySecondOfTheSpurt() {
        UdpTxPath p = new UdpTxPath();
        assertTrue(p.onPress(0, 100));
        assertFalse(p.pingDue(999));
        assertTrue(p.pingDue(1_000));
        assertFalse(p.pingDue(1_500));
        assertTrue(p.pingDue(2_000));
        p.onSpurtEnd();
        assertFalse(p.pingDue(5_000));
    }

    @Test
    public void healthyUdpStaysOnUdpWhilePongsKeepComing() {
        UdpTxPath p = new UdpTxPath();
        long lastRx = -50;
        long pongLands = -1;
        assertTrue(p.onPress(0, 50));
        for (long t = 20; t < 10_000; t += 20) {
            if (pongLands >= 0 && t >= pongLands) {
                lastRx = pongLands;
                pongLands = -1;
            }
            if (p.pingDue(t)) {
                pongLands = t + 80; // 80 ms round trip
            }
            assertTrue("packet at " + t, p.useUdp(t, age(t, lastRx)));
        }
    }

    @Test
    public void unknownAgeOnUdpMeansTheTunnel() {
        UdpTxPath p = new UdpTxPath();
        assertTrue(p.onPress(0, 0));
        assertFalse(p.useUdp(20, NONE));
    }

    @Test
    public void voiceActivationOpensASpurtOnlyWithoutAPress() {
        UdpTxPath p = new UdpTxPath();
        assertTrue(p.onTalkStartWithoutPress(0, NONE));
        assertTrue(p.inSpurt());
        p.onSpurtEnd();
        p.onPress(1_000, 10);
        assertFalse(p.onTalkStartWithoutPress(1_100, 10));
    }

    @Test
    public void withoutASpurtOnlyAFreshDatagramPicksUdp() {
        UdpTxPath p = new UdpTxPath();
        assertFalse(p.useUdp(100_000, 30_000));
        assertTrue(p.useUdp(100_020, 30));
        p.reset();
        assertFalse(p.inSpurt());
        assertFalse(p.useUdp(100_040, 2_500));
    }
}
