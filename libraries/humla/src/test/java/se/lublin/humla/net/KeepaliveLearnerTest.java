package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class KeepaliveLearnerTest {
    private static final int VPS_TIMEOUT_S = 600;
    private static final int NAS_TIMEOUT_S = 300;
    private static final long NOW = 1_000_000_000L;

    /** Drives probes against a carrier whose NAT drops idle TCP flows after natTimeoutS. */
    private static KeepaliveLearner learnAgainst(int natTimeoutS, int serverTimeoutS) {
        KeepaliveLearner l = new KeepaliveLearner();
        for (int i = 0; i < 100; i++) {
            int next = l.nextProbeS(serverTimeoutS, NOW);
            if (next == 0) {
                return l;
            }
            l.onProbeResult(next, next < natTimeoutS, NOW);
        }
        throw new AssertionError("learning did not converge");
    }

    @Test
    public void unknownNetworkUsesDefaultAndProbesDefaultFirst() {
        KeepaliveLearner l = new KeepaliveLearner();
        assertEquals(KeepaliveLearner.BASE_S, l.mainIntervalS(VPS_TIMEOUT_S));
        assertEquals(KeepaliveLearner.BASE_S, l.nextProbeS(VPS_TIMEOUT_S, NOW));
    }

    @Test
    public void unknownServerTimeoutNeverExceedsDefault() {
        KeepaliveLearner l = learnAgainst(1000, VPS_TIMEOUT_S);
        assertEquals(KeepaliveLearner.BASE_S, l.mainIntervalS(0));
    }

    @Test
    public void generousNatLearnsUpToServerCap() {
        KeepaliveLearner l = learnAgainst(1800, VPS_TIMEOUT_S);
        int main = l.mainIntervalS(VPS_TIMEOUT_S);
        // Two missed pings must still stay under the server inactivity timeout.
        assertTrue(2 * main < VPS_TIMEOUT_S);
        assertTrue("main=" + main, main >= 240);
    }

    @Test
    public void nasTimeoutCapsMainInterval() {
        KeepaliveLearner l = learnAgainst(1800, NAS_TIMEOUT_S);
        int main = l.mainIntervalS(NAS_TIMEOUT_S);
        assertTrue(2 * main < NAS_TIMEOUT_S);
        assertTrue(main >= KeepaliveLearner.BASE_S);
    }

    @Test
    public void moderateNatStaysBelowNatTimeoutWithMargin() {
        KeepaliveLearner l = learnAgainst(300, VPS_TIMEOUT_S);
        int main = l.mainIntervalS(VPS_TIMEOUT_S);
        assertTrue("main=" + main, main < 300 - 20);
        assertTrue("main=" + main, main >= 210);
    }

    @Test
    public void aggressiveNatLearnsDownBelowDefault() {
        KeepaliveLearner l = learnAgainst(100, VPS_TIMEOUT_S);
        int main = l.mainIntervalS(VPS_TIMEOUT_S);
        assertTrue("main=" + main, main < 100);
        assertTrue(main >= KeepaliveLearner.MIN_S);
    }

    @Test
    public void veryAggressiveNatFallsBackToMinimum() {
        KeepaliveLearner l = learnAgainst(20, VPS_TIMEOUT_S);
        assertEquals(KeepaliveLearner.MIN_S, l.mainIntervalS(VPS_TIMEOUT_S));
    }

    @Test
    public void probesNeverReachServerTimeout() {
        KeepaliveLearner l = new KeepaliveLearner();
        for (int i = 0; i < 100; i++) {
            int next = l.nextProbeS(NAS_TIMEOUT_S, NOW);
            if (next == 0) {
                break;
            }
            assertTrue(next < NAS_TIMEOUT_S);
            l.onProbeResult(next, true, NOW);
        }
    }

    @Test
    public void mainDropAboveConfirmedLowersInterval() {
        KeepaliveLearner l = new KeepaliveLearner();
        assertTrue(l.onMainDropped(KeepaliveLearner.BASE_S, NOW));
        assertTrue(l.mainIntervalS(VPS_TIMEOUT_S) < KeepaliveLearner.BASE_S);
    }

    @Test
    public void singleMainDropWithinConfirmedIsIgnoredButRepeatResets() {
        KeepaliveLearner l = learnAgainst(1800, VPS_TIMEOUT_S);
        int main = l.mainIntervalS(VPS_TIMEOUT_S);
        assertFalse(l.onMainDropped(main, NOW));
        assertEquals(main, l.mainIntervalS(VPS_TIMEOUT_S));
        assertTrue(l.onMainDropped(main, NOW));
        assertTrue(l.mainIntervalS(VPS_TIMEOUT_S) < main);
    }

    @Test
    public void staleFailureIsRetriedAfterTtl() {
        KeepaliveLearner l = learnAgainst(300, VPS_TIMEOUT_S);
        assertEquals(0, l.nextProbeS(VPS_TIMEOUT_S, NOW));
        assertTrue(l.nextProbeS(VPS_TIMEOUT_S, NOW + KeepaliveLearner.FAILURE_TTL_MS + 1) > 0);
    }

    @Test
    public void encodeDecodeRoundTrip() {
        KeepaliveLearner l = learnAgainst(300, VPS_TIMEOUT_S);
        KeepaliveLearner copy = KeepaliveLearner.decode(l.encode());
        assertEquals(l.encode(), copy.encode());
        assertEquals(l.mainIntervalS(VPS_TIMEOUT_S), copy.mainIntervalS(VPS_TIMEOUT_S));
    }

    @Test
    public void decodeGarbageGivesFreshLearner() {
        assertEquals(new KeepaliveLearner().encode(), KeepaliveLearner.decode("x,y").encode());
        assertEquals(new KeepaliveLearner().encode(), KeepaliveLearner.decode(null).encode());
    }
}
