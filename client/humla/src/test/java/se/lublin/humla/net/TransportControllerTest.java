package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TransportControllerTest {

    @Test
    public void wifiHealthyUdpNeverFallsBackWhenBothSidesHaveGoodPackets() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();
        assertTrue(tc.isUsingUdp());

        String warn = tc.evaluateInitialUdpCheck(45_000_000L, 5L, 5L);
        assertNull(warn);
        assertTrue(tc.isUsingUdp());
        assertFalse(tc.isUdpBlocked());
        assertEquals(0L, tc.getUdpFallbackCount());
    }

    @Test
    public void initialUdpCheckFallsBackWhenLocalGoodIsZeroAfter20s() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();

        assertNull(tc.evaluateInitialUdpCheck(15_000_000L, 2L, 0L));
        String warn = tc.evaluateInitialUdpCheck(25_000_000L, 2L, 0L);
        assertNotNull(warn);
        assertFalse(tc.isUsingUdp());
        assertTrue(tc.isUdpBlocked());
        assertEquals(1L, tc.getUdpFallbackCount());
    }

    @Test
    public void cellularTcpStandbyPromotesOnVoiceAndDemotesOnIdle() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();

        assertEquals(TransportController.StandbyTransition.SWITCH_TO_TCP,
                tc.setTcpStandby(true, true, true));
        assertFalse(tc.isUsingUdp());
        assertTrue(tc.shouldForceTcp());

        // Voice activity promotes immediately to UDP
        assertTrue(tc.onVoiceActivity(true, true));
        assertTrue(tc.isUsingUdp());
        assertFalse(tc.shouldForceTcp());
        // Duplicate voice activity while already promoted returns false
        assertFalse(tc.onVoiceActivity(true, true));

        // Still talking when idle timer fires -> reschedule
        assertEquals(TransportController.IdleTimeoutAction.RESCHEDULE,
                tc.onVoiceUdpIdleTimeout(true, true));
        assertTrue(tc.isUsingUdp());

        // Idle -> demote back to TCP standby
        assertEquals(TransportController.IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY,
                tc.onVoiceUdpIdleTimeout(true, false));
        assertFalse(tc.isUsingUdp());
        assertTrue(tc.shouldForceTcp());
    }

    @Test
    public void slidingWindowFallbackAndRecoveryWorkDeterministically() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();

        tc.markUdpPingSent();
        assertFalse(tc.onUdpPingTickCheckFallback()); // missed #1
        tc.markUdpPingSent();
        assertTrue(tc.onUdpPingTickCheckFallback());  // missed #2 -> fallback
        assertFalse(tc.isUsingUdp());
        assertTrue(tc.isUdpBlocked());

        // 3 consecutive healthy UDP pongs recover UDP
        assertFalse(tc.onUdpPongReceived(true, 10L));
        assertFalse(tc.onUdpPongReceived(true, 11L));
        assertTrue(tc.onUdpPongReceived(true, 12L));
        assertTrue(tc.isUsingUdp());
        assertFalse(tc.isUdpBlocked());
    }
}
