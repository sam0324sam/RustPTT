package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BeaconStateTest {

    @Test
    public void defaultIntervalIsOneMinute() {
        assertEquals(BeaconState.BEACON_INTERVAL_MS, new BeaconState().nextBeaconIntervalMs());
    }

    @Test
    public void criticalBatteryWinsOverEverything() {
        BeaconState s = new BeaconState();
        s.batteryPercent = 10;
        s.wifiStationary = true;
        s.noSkyFailures = 5;
        assertEquals(BeaconState.CRITICAL_BATTERY_INTERVAL_MS, s.nextBeaconIntervalMs());
        s.charging = true;
        assertEquals(BeaconState.STATIONARY_WIFI_DEEP_INTERVAL_MS, s.nextBeaconIntervalMs());
    }

    @Test
    public void failureBackoffBeatsLowBatteryAndStationary() {
        BeaconState s = new BeaconState();
        s.batteryPercent = 20;
        s.outdoorStationary = true;
        s.coldFailures = 2;
        assertEquals(10 * 60 * 1000L, s.nextBeaconIntervalMs());
        s.coldFailures = 0;
        assertEquals(BeaconState.LOW_BATTERY_INTERVAL_MS, s.nextBeaconIntervalMs());
        s.batteryPercent = 80;
        assertEquals(BeaconState.STATIONARY_OUTDOOR_INTERVAL_MS, s.nextBeaconIntervalMs());
    }

    @Test
    public void resetBackoffClearsFailuresAndMakesXtraDueWithoutAFix() {
        BeaconState s = new BeaconState();
        s.coldFailures = 3;
        s.noSkyFailures = 2;
        s.lastXtraInjectionMs = 1_000L;
        assertTrue(s.isEphemerisStale(5_000L));
        s.resetBackoff(5_000L);
        assertEquals(0, s.coldFailures);
        assertEquals(0, s.noSkyFailures);
        assertEquals(BeaconState.NEVER, s.lastXtraInjectionMs);
        assertEquals(BeaconState.BEACON_INTERVAL_MS, s.nextBeaconIntervalMs());
    }
}
