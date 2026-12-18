package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class KeepaliveIntervalTest {

    /**
     * Minimum server timeout supported by cellular TCP standby. The 120s base interval is used before
     * (or without) a keepalive probe reporting the real timeout, so it must survive here; RustPTT-Server
     * defaults to 600.
     */
    private static final int SERVER_TIMEOUT_SECONDS = 270;

    @Test
    public void tcpStandbyIntervalIsNotClampedAway() {
        int standby = HumlaConnection.PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS;
        assertEquals(standby, HumlaConnection.clampPingIntervalSeconds(standby));
    }

    @Test
    public void twoMissedStandbyPingsStayUnderServerTimeout() {
        // Server resets activity on every TCP message; the client's watchdog gives up after 2 missed pongs.
        assertTrue(2 * HumlaConnection.PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS < SERVER_TIMEOUT_SECONDS);
    }

    @Test
    public void standbyIsLongerThanUdpKeepalive() {
        assertTrue(HumlaConnection.PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS
                > HumlaConnection.PING_INTERVAL_CELLULAR_SECONDS);
    }

    @Test
    public void clampBounds() {
        assertEquals(HumlaConnection.MIN_PING_INTERVAL_SECONDS, HumlaConnection.clampPingIntervalSeconds(1));
        assertEquals(HumlaConnection.MAX_PING_INTERVAL_SECONDS, HumlaConnection.clampPingIntervalSeconds(10_000));
    }
}
