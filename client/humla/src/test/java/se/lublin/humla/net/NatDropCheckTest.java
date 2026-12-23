package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class NatDropCheckTest {
    private static final String CARRIER = "46692";
    private final NatDropCheck mCheck = new NatDropCheck();

    @Test
    public void quickReconnectOnTheSameCarrierBlamesTheInterval() {
        mCheck.onPingTimeout(CARRIER, 435, 1_000);
        assertEquals(435, mCheck.onSynchronized(CARRIER, 6_000));
        // Counted once.
        assertEquals(0, mCheck.onSynchronized(CARRIER, 7_000));
    }

    @Test
    public void radioLossNeverShortensTheLearnedInterval() {
        // The first reconnect fails too: there was no network.
        mCheck.onPingTimeout(CARRIER, 435, 1_000);
        mCheck.clear();
        assertEquals(0, mCheck.onSynchronized(CARRIER, 12_000));

        // The reconnect had to wait for the network to come back.
        mCheck.onPingTimeout(CARRIER, 435, 1_000);
        assertEquals(0, mCheck.onSynchronized(CARRIER, 60_000));
    }

    @Test
    public void otherNetworkSaysNothingAboutTheCarrier() {
        mCheck.onPingTimeout(CARRIER, 435, 1_000);
        assertEquals(0, mCheck.onSynchronized("46601", 5_000));
        mCheck.onPingTimeout(CARRIER, 435, 1_000);
        assertEquals("on Wi-Fi", 0, mCheck.onSynchronized(null, 5_000));
        assertEquals("no drop", 0, mCheck.onSynchronized(CARRIER, 5_000));
    }
}
