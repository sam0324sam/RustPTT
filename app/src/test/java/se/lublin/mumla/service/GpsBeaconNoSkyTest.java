package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GpsBeaconNoSkyTest {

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
    public void usableSignalCountsAsSky() {
        assertFalse(GpsBeaconManager.isNoSkySample(1, GpsBeaconManager.NO_SKY_MIN_USABLE_CN0));
        assertFalse(GpsBeaconManager.isNoSkySample(5, 32f));
    }
}
