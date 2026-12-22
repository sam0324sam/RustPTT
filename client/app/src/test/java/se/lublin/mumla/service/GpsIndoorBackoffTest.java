package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GpsIndoorBackoffTest {
    private static final long MIN = 60_000L;

    @Test
    public void noFailuresMeansNoBackoff() {
        assertEquals(0L, BeaconState.failureBackoffMs(0, 0));
    }

    @Test
    public void coldFailuresStepByFiveMinutesUpToFifteen() {
        assertEquals(5 * MIN, BeaconState.failureBackoffMs(1, 0));
        assertEquals(10 * MIN, BeaconState.failureBackoffMs(2, 0));
        assertEquals(15 * MIN, BeaconState.failureBackoffMs(5, 0));
    }

    @Test
    public void twoNoSkyFailuresGoStraightToDeepBackoff() {
        assertEquals(5 * MIN, BeaconState.failureBackoffMs(1, 1));
        assertEquals(30 * MIN, BeaconState.failureBackoffMs(2, 2));
    }

    @Test
    public void pttResetsBackoffAtMostEveryFifteenMinutes() {
        long t = 100 * MIN;
        assertTrue(MotionHints.backoffWakeAllowed(t, 0L, MotionHints.PTT_WAKE_COOLDOWN_MS));
        assertFalse(MotionHints.backoffWakeAllowed(t + 14 * MIN, t, MotionHints.PTT_WAKE_COOLDOWN_MS));
        assertTrue(MotionHints.backoffWakeAllowed(t + 15 * MIN, t, MotionHints.PTT_WAKE_COOLDOWN_MS));
    }

    @Test
    public void cellWakeHasItsOwnShorterCooldown() {
        long t = 100 * MIN;
        assertFalse(MotionHints.backoffWakeAllowed(t + 4 * MIN, t, MotionHints.CELL_WAKE_COOLDOWN_MS));
        assertTrue(MotionHints.backoffWakeAllowed(t + 5 * MIN, t, MotionHints.CELL_WAKE_COOLDOWN_MS));
    }
}
