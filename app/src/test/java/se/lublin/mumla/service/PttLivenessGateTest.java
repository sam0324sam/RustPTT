package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PttLivenessGateTest {

    @Test
    public void recentServerDataGrantsWithoutProbe() {
        PttLivenessGate gate = new PttLivenessGate();
        assertFalse(gate.needsProbe(0L));
        assertFalse(gate.needsProbe(PttLivenessGate.FRESH_WINDOW_MS));
    }

    @Test
    public void quietServerOrNoDataNeedsProbe() {
        PttLivenessGate gate = new PttLivenessGate();
        assertTrue(gate.needsProbe(PttLivenessGate.FRESH_WINDOW_MS + 1));
        assertTrue(gate.needsProbe(Long.MAX_VALUE));
    }

    @Test
    public void afterServerDownEveryPressProbesUntilAlive() {
        PttLivenessGate gate = new PttLivenessGate();
        gate.onServerDown();
        assertTrue(gate.isServerDownConfirmed());
        assertTrue(gate.needsProbe(0L));
        gate.onServerAlive();
        assertFalse(gate.isServerDownConfirmed());
        assertFalse(gate.needsProbe(0L));
    }
}
