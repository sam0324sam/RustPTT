package se.lublin.mumla.service;

import android.location.Location;

import se.lublin.mumla.location.LeadTimeEstimator;

/**
 * The state the GPS beacon parts share (see {@link GpsBeaconManager}): failure counts, the last
 * accurate fix, the stationary flags, battery, heartbeat timing. Main thread unless marked volatile.
 * Also the sampling intervals, as {@link #nextBeaconIntervalMs()}.
 */
final class BeaconState {
    static final long BEACON_INTERVAL_MS = 60 * 1000L;
    static final long STATIONARY_OUTDOOR_INTERVAL_MS = 5 * 60 * 1000L;
    static final long STATIONARY_WIFI_DEEP_INTERVAL_MS = 30 * 60 * 1000L;
    static final long LOW_BATTERY_INTERVAL_MS = 5 * 60 * 1000L;
    static final long CRITICAL_BATTERY_INTERVAL_MS = 30 * 60 * 1000L;
    static final long COLD_BACKOFF_STEP_MS = 5 * 60 * 1000L;
    static final long MAX_COLD_BACKOFF_INTERVAL_MS = 15 * 60 * 1000L;
    static final long INDOOR_DEEP_BACKOFF_INTERVAL_MS = 30 * 60 * 1000L;
    /** Two indoor (no-sky) failures in a row are enough: a third and fourth try almost never see sky either. */
    static final int INDOOR_NO_SKY_DEEP_THRESHOLD = 2;
    static final long EPHEMERIS_STALE_MS = 2 * 3600 * 1000L;
    /** "No sample yet": far enough in the past that every interval has elapsed, without overflow. */
    static final long NEVER = Long.MIN_VALUE / 4;

    boolean started = false;
    int coldFailures = 0;
    int noSkyFailures = 0;
    Location lastAccurateLocation;
    long lastGpsFixElapsedMs = 0L;
    boolean outdoorStationary = false;
    boolean wifiStationary = false;
    long lastXtraInjectionMs = NEVER;
    /** Heartbeat time (aligned samples) or start time (immediate samples) of the last sample. */
    long lastSampleAnchorMs = NEVER;
    boolean reportNowPending = false;
    LeadTimeEstimator leadTime = new LeadTimeEstimator(false);

    // Written on the ping thread.
    volatile int heartbeatIntervalS = 0;
    volatile long lastModemActivityElapsedMs = 0L;
    volatile boolean hadWifi = false;
    volatile int batteryPercent = 100;
    volatile boolean charging = false;

    boolean isEphemerisStale(long nowElapsedMs) {
        return lastAccurateLocation == null
                || lastGpsFixElapsedMs == 0L
                || (nowElapsedMs - lastGpsFixElapsedMs) >= EPHEMERIS_STALE_MS;
    }

    /** A sign of movement ends the GPS backoff; a stale ephemeris also makes XTRA due again. */
    void resetBackoff(long nowElapsedMs) {
        coldFailures = 0;
        noSkyFailures = 0;
        if (isEphemerisStale(nowElapsedMs)) {
            lastXtraInjectionMs = NEVER;
        }
    }

    /** Minimum time from the last sample to the next one; the source of SamplingPolicy's nextAllowedMs. */
    long nextBeaconIntervalMs() {
        if (BatteryPolicy.isCritical(batteryPercent, charging)) {
            return CRITICAL_BATTERY_INTERVAL_MS;
        }
        if (wifiStationary) {
            return STATIONARY_WIFI_DEEP_INTERVAL_MS;
        }
        long backoff = failureBackoffMs(coldFailures, noSkyFailures);
        if (backoff > 0L) {
            return backoff;
        }
        if (BatteryPolicy.isBeaconLow(batteryPercent, charging)) {
            return LOW_BATTERY_INTERVAL_MS;
        }
        if (outdoorStationary) {
            return STATIONARY_OUTDOOR_INTERVAL_MS;
        }
        return BEACON_INTERVAL_MS;
    }

    /** Wait after failed fixes: 5/10/15 min by cold failures, 30 min after two indoor (no-sky) ones; 0 if none. */
    static long failureBackoffMs(int coldFailures, int noSkyFailures) {
        if (noSkyFailures >= INDOOR_NO_SKY_DEEP_THRESHOLD) {
            return INDOOR_DEEP_BACKOFF_INTERVAL_MS;
        }
        if (coldFailures > 0) {
            return Math.min(COLD_BACKOFF_STEP_MS * coldFailures, MAX_COLD_BACKOFF_INTERVAL_MS);
        }
        return 0L;
    }
}
