package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GpsBeaconXtraCooldownTest {
    private static final long SIX_HOURS = GpsBeaconManager.XTRA_INJECTION_INTERVAL_MS;

    @Test
    public void neverInjectedIsDueRightAfterBoot() {
        assertTrue(GpsBeaconManager.isXtraInjectionDue(5_000, GpsBeaconManager.NEVER));
    }

    @Test
    public void withinSixHoursIsNotDue() {
        long last = 10_000;
        assertFalse(GpsBeaconManager.isXtraInjectionDue(last + SIX_HOURS - 1, last));
    }

    @Test
    public void afterSixHoursIsDue() {
        long last = 10_000;
        assertTrue(GpsBeaconManager.isXtraInjectionDue(last + SIX_HOURS, last));
    }
}
