package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GpsIndoorBackoffTest {
    private static final long MIN = 60_000L;

    @Test
    public void noFailuresMeansNoBackoff() {
        assertEquals(0L, GpsBeaconManager.failureBackoffMs(0, 0));
    }

    @Test
    public void coldFailuresStepByFiveMinutesUpToFifteen() {
        assertEquals(5 * MIN, GpsBeaconManager.failureBackoffMs(1, 0));
        assertEquals(10 * MIN, GpsBeaconManager.failureBackoffMs(2, 0));
        assertEquals(15 * MIN, GpsBeaconManager.failureBackoffMs(5, 0));
    }

    @Test
    public void twoNoSkyFailuresGoStraightToDeepBackoff() {
        assertEquals(5 * MIN, GpsBeaconManager.failureBackoffMs(1, 1));
        assertEquals(30 * MIN, GpsBeaconManager.failureBackoffMs(2, 2));
    }

    @Test
    public void pttResetsBackoffAtMostEveryFifteenMinutes() {
        long t = 100 * MIN;
        assertTrue(GpsBeaconManager.backoffWakeAllowed(t, 0L, GpsBeaconManager.PTT_WAKE_COOLDOWN_MS));
        assertFalse(GpsBeaconManager.backoffWakeAllowed(t + 14 * MIN, t, GpsBeaconManager.PTT_WAKE_COOLDOWN_MS));
        assertTrue(GpsBeaconManager.backoffWakeAllowed(t + 15 * MIN, t, GpsBeaconManager.PTT_WAKE_COOLDOWN_MS));
    }

    @Test
    public void cellWakeHasItsOwnShorterCooldown() {
        long t = 100 * MIN;
        assertFalse(GpsBeaconManager.backoffWakeAllowed(t + 4 * MIN, t, GpsBeaconManager.CELL_WAKE_COOLDOWN_MS));
        assertTrue(GpsBeaconManager.backoffWakeAllowed(t + 5 * MIN, t, GpsBeaconManager.CELL_WAKE_COOLDOWN_MS));
    }
}
