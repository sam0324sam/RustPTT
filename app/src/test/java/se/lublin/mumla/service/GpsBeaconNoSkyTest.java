package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GpsBeaconNoSkyTest {

    private static final long MIN = 60_000L;

    @Test
    public void noSatellitesIsNoSky() {
        assertTrue(GpsBeaconManager.isNoSkySample(0, 0f));
    }

    @Test
    public void singleFaintGlintIsStillNoSky() {
        // Field log 2026-12-10 09:55: sig=1, maxCn0=14 reset deep backoff and caused 4 extra 15m samples.
        assertTrue(GpsBeaconManager.isNoSkySample(1, 14f));
    }

    @Test
    public void justBelowUsableThresholdIsNoSky() {
        assertTrue(GpsBeaconManager.isNoSkySample(3, GpsBeaconManager.NO_SKY_MIN_USABLE_CN0 - 0.1f));
    }

    @Test
    public void nanCn0IsNoSky() {
        assertTrue(GpsBeaconManager.isNoSkySample(2, Float.NaN));
    }

    @Test
    public void usableSignalCountsAsSky() {
        assertFalse(GpsBeaconManager.isNoSkySample(1, GpsBeaconManager.NO_SKY_MIN_USABLE_CN0));
        assertFalse(GpsBeaconManager.isNoSkySample(5, 32f));
    }

    @Test
    public void earlyAbortWhenSkyStillDark() {
        assertTrue(GpsBeaconManager.shouldAbortNoSkyEarly(0, 0f, false, false));
        assertTrue(GpsBeaconManager.shouldAbortNoSkyEarly(1, 14f, false, false));
    }

    @Test
    public void noEarlyAbortOnceSkyIsUsable() {
        // Field log 2026-12-17 12:59: sig=7, maxCn0=32 outdoors must keep searching (and may extend).
        assertFalse(GpsBeaconManager.shouldAbortNoSkyEarly(7, 32f, false, false));
        assertFalse(GpsBeaconManager.shouldAbortNoSkyEarly(1, GpsBeaconManager.NO_SKY_MIN_USABLE_CN0, false, false));
    }

    @Test
    public void noEarlyAbortWithCoarseFixOrAfterExtension() {
        assertFalse(GpsBeaconManager.shouldAbortNoSkyEarly(0, 0f, true, false));
        assertFalse(GpsBeaconManager.shouldAbortNoSkyEarly(0, 0f, false, true));
    }

    @Test
    public void earlyAbortFiresBeforeEitherFixTimeout() {
        assertTrue(GpsBeaconManager.GPS_NO_SKY_EARLY_ABORT_MS < GpsBeaconManager.GPS_FIX_TIMEOUT_MS);
        assertTrue(GpsBeaconManager.GPS_NO_SKY_EARLY_ABORT_MS < GpsBeaconManager.GPS_COLD_FIX_TIMEOUT_MS);
    }

    @Test
    public void noRescheduleWhenIntervalShrinksOrUnchanged() {
        // Mid-period immediate beacon in 30m deep backoff, then a usable signal resets no-sky (30m -> 15m):
        // keep the existing schedule instead of firing a back-to-back search.
        assertEquals(-1L, GpsBeaconManager.computeBackoffRescheduleDelayMs(30 * MIN, 15 * MIN, 1_000L, 91_000L));
        // Outdoor stationary 5m -> moving 1m after a long coarse fix must not reschedule either.
        assertEquals(-1L, GpsBeaconManager.computeBackoffRescheduleDelayMs(5 * MIN, 1 * MIN, 1_000L, 136_000L));
        assertEquals(-1L, GpsBeaconManager.computeBackoffRescheduleDelayMs(15 * MIN, 15 * MIN, 1_000L, 91_000L));
    }

    @Test
    public void noRescheduleBeforeFirstPeriodicRun() {
        assertEquals(-1L, GpsBeaconManager.computeBackoffRescheduleDelayMs(0L, 30 * MIN, 1_000L, 91_000L));
    }

    @Test
    public void grownIntervalIsAnchoredAtFixStart() {
        // 15m cold backoff -> 30m indoor deep after a 90s failed fix: next sample 28.5m from now.
        assertEquals(30 * MIN - 90_000L,
                GpsBeaconManager.computeBackoffRescheduleDelayMs(15 * MIN, 30 * MIN, 10_000L, 100_000L));
    }

    @Test
    public void grownIntervalNeverSchedulesSoonerThanBeaconInterval() {
        // 1m -> 5m but the fix (with outdoor extension) already took 4.5m: clamp to 1m, never 0.
        assertEquals(GpsBeaconManager.BEACON_INTERVAL_MS,
                GpsBeaconManager.computeBackoffRescheduleDelayMs(1 * MIN, 5 * MIN, 1L, 270_001L));
    }
}
