package se.lublin.mumla.service;

import org.junit.Test;

import se.lublin.humla.HumlaService;

import static org.junit.Assert.assertEquals;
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
    public void heartbeatAlignedFixTimeoutIsAbout45s() {
        assertEquals(45_000L, GpsBeaconManager.GPS_FIX_TIMEOUT_MS);
    }

    @Test
    public void pttPingAtMostOncePer60sAndOnlyWithQueued() {
        long t0 = 1_000_000L;
        // Nothing queued: never ping, however long ago the last one was.
        assertFalse(GpsBeaconManager.shouldPingOnPtt(t0, 0L, 0));
        assertFalse(GpsBeaconManager.shouldPingOnPtt(t0, t0 - 10 * 60_000L, 0));
        // Queued and never pinged before: ping.
        assertTrue(GpsBeaconManager.shouldPingOnPtt(t0, 0L, 1));
        // Within 60s of the last PTT ping: hold off.
        assertFalse(GpsBeaconManager.shouldPingOnPtt(t0 + 1_000L, t0, 3));
        assertFalse(GpsBeaconManager.shouldPingOnPtt(t0 + 59_999L, t0, 3));
        // 60s later: ping again.
        assertTrue(GpsBeaconManager.shouldPingOnPtt(t0 + 60_000L, t0, 3));
    }

    @Test
    public void pttPingWorksRightAfterBoot() {
        // elapsedRealtime can be below 60s just after boot; "never pinged" must still allow a ping.
        assertTrue(GpsBeaconManager.shouldPingOnPtt(5_000L, 0L, 1));
    }

    @Test
    public void gpsWakesLeadSecondsBeforeTheHeartbeat() {
        assertEquals(100_000L - 45_000L, GpsBeaconManager.alignedWakeAtMs(100_000L, 45, 10_000L));
        assertEquals(100_000L - 20_000L, GpsBeaconManager.alignedWakeAtMs(100_000L, 20, 10_000L));
    }

    @Test
    public void gpsWakesNowWhenTheLeadIsLongerThanTheWaitForTheHeartbeat() {
        // 25s heartbeat on 4G with a 45s lead: start immediately, never schedule in the past.
        assertEquals(80_000L, GpsBeaconManager.alignedWakeAtMs(100_000L, 45, 80_000L));
    }

    @Test
    public void connectedAlarmUsesTheHeartbeatLead() {
        // Heartbeat in 90s, lead 45s: wake in 45s.
        assertEquals(45_000L, GpsBeaconManager.nextAlarmDelayMs(true, 10_000L, 100_000L, 45, 120));
        // Lead longer than the wait for the heartbeat: wake now.
        assertEquals(0L, GpsBeaconManager.nextAlarmDelayMs(true, 80_000L, 100_000L, 45, 25));
    }

    @Test
    public void disconnectedAlarmUsesTheLearnedHeartbeatInterval() {
        assertEquals(120_000L, GpsBeaconManager.nextAlarmDelayMs(false, 10_000L, 100_000L, 45, 120));
        assertEquals(25_000L, GpsBeaconManager.nextAlarmDelayMs(false, 10_000L, 0L, 20, 25));
    }

    @Test
    public void disconnectedAlarmWithoutLearnedIntervalUses300s() {
        assertEquals(300_000L, GpsBeaconManager.nextAlarmDelayMs(false, 10_000L, 0L, 45, 0));
    }

    @Test
    public void offlineSamplingOnlyWhileTryingToConnect() {
        assertTrue(GpsBeaconManager.wantsOfflineSampling(HumlaService.ConnectionState.CONNECTING, false));
        assertTrue(GpsBeaconManager.wantsOfflineSampling(HumlaService.ConnectionState.CONNECTION_LOST, true));
        // Lost and not reconnecting (e.g. rejected credentials), connected, or logged out: no offline ticks.
        assertFalse(GpsBeaconManager.wantsOfflineSampling(HumlaService.ConnectionState.CONNECTION_LOST, false));
        assertFalse(GpsBeaconManager.wantsOfflineSampling(HumlaService.ConnectionState.CONNECTED, false));
        assertFalse(GpsBeaconManager.wantsOfflineSampling(HumlaService.ConnectionState.DISCONNECTED, false));
        assertFalse(GpsBeaconManager.wantsOfflineSampling(null, true));
    }

    @Test
    public void connectPlansTheAlignedSampleForAPendingHeartbeat() {
        // The ServerSync heartbeat notice reached the main looper before onConnected (state still CONNECTING):
        // the connected transition must plan it, or the first sample slips a whole heartbeat interval.
        assertTrue(GpsBeaconManager.shouldPlanAlignedOnConnect(true, 100_000L, 10_000L));
    }

    @Test
    public void connectDoesNotPlanAPastOrUnknownHeartbeat() {
        assertFalse(GpsBeaconManager.shouldPlanAlignedOnConnect(true, 10_000L, 10_000L));
        assertFalse(GpsBeaconManager.shouldPlanAlignedOnConnect(true, 0L, 10_000L));
        assertFalse(GpsBeaconManager.shouldPlanAlignedOnConnect(false, 100_000L, 10_000L));
    }

    @Test
    public void wifiSkipsGpsUnlessReportNowIsPending() {
        assertTrue(GpsBeaconManager.skipGpsOnWifi(true, false));
        // REPORT_NOW ("locate now") wants a fresh fix even on Wi-Fi.
        assertFalse(GpsBeaconManager.skipGpsOnWifi(true, true));
        assertFalse(GpsBeaconManager.skipGpsOnWifi(false, false));
    }

    @Test
    public void wifiConnectingNeverCancelsAReportNowFix() {
        assertTrue(GpsBeaconManager.cancelFixOnWifiConnected(true, false));
        assertFalse(GpsBeaconManager.cancelFixOnWifiConnected(true, true));
        assertFalse(GpsBeaconManager.cancelFixOnWifiConnected(false, false));
    }

    @Test
    public void xtraOnlyWhenOnWifiOrModemJustWokeUp() {
        long now = 500_000L;
        assertTrue(GpsBeaconManager.isModemLikelyAwake(true, now, 0L));
        assertTrue(GpsBeaconManager.isModemLikelyAwake(false, now, now - 10_000L));
        assertFalse(GpsBeaconManager.isModemLikelyAwake(false, now, now - 10_001L));
        assertFalse(GpsBeaconManager.isModemLikelyAwake(false, now, 0L));
    }

    @Test
    public void sourceTagsMapToProtocolSources() {
        assertEquals(0, GpsBeaconManager.sourceForTag("GPS"));
        assertEquals(1, GpsBeaconManager.sourceForTag("GPS粗略"));
        assertEquals(1, GpsBeaconManager.sourceForTag("網路定位"));
        assertEquals(2, GpsBeaconManager.sourceForTag("最後已知"));
        assertEquals(2, GpsBeaconManager.sourceForTag("快取定位"));
        assertEquals(3, GpsBeaconManager.sourceForTag("Wi-Fi靜止"));
    }
}
