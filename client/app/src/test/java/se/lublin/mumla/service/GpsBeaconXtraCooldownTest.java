package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GpsBeaconXtraCooldownTest {
    private static final long SIX_HOURS = GpsFixAcquirer.XTRA_INJECTION_INTERVAL_MS;

    @Test
    public void neverInjectedIsDueRightAfterBoot() {
        assertTrue(GpsFixAcquirer.isXtraInjectionDue(5_000, BeaconState.NEVER));
    }

    @Test
    public void withinSixHoursIsNotDue() {
        long last = 10_000;
        assertFalse(GpsFixAcquirer.isXtraInjectionDue(last + SIX_HOURS - 1, last));
    }

    @Test
    public void afterSixHoursIsDue() {
        long last = 10_000;
        assertTrue(GpsFixAcquirer.isXtraInjectionDue(last + SIX_HOURS, last));
    }
}
