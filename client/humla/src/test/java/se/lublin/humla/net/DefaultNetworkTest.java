package se.lublin.humla.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** When the old connection must be probed because the network under it changed or came back. */
public class DefaultNetworkTest {
    private final DefaultNetwork<String> network = new DefaultNetwork<>("cell");

    @Test
    public void sameNetworkReportedAgainNeedsNoProbe() {
        assertFalse(network.onAvailable("cell"));
        assertFalse(network.onAvailable("cell"));
    }

    @Test
    public void switchedNetworkNeedsOneProbe() {
        assertTrue(network.onAvailable("wifi"));
        assertFalse(network.onAvailable("wifi"));
    }

    @Test
    public void networkBackAfterATotalLossNeedsOneProbe() {
        network.onLost();
        assertTrue(network.onAvailable("cell-2"));
        assertFalse(network.onAvailable("cell-2"));
    }

    /** The very same network can come back too. */
    @Test
    public void sameNetworkBackAfterALossNeedsAProbe() {
        network.onLost();
        assertTrue(network.onAvailable("cell"));
    }

    @Test
    public void flappingGivesOneProbePerRecovery() {
        int probes = 0;
        for (int i = 0; i < 5; i++) {
            network.onLost();
            network.onLost();
            probes += network.onAvailable("cell") ? 1 : 0;
            probes += network.onAvailable("cell") ? 1 : 0;
        }
        assertTrue("probes=" + probes, probes == 5);
    }
}
