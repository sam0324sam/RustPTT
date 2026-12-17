package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class KeepaliveIntervalTest {

    /** RustPTT-Server deploy default (mumble-server.ini timeout=300). */
    private static final int SERVER_TIMEOUT_SECONDS = 300;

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
