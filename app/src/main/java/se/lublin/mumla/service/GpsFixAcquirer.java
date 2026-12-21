package se.lublin.mumla.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

import se.lublin.mumla.location.FixConverger;
import se.lublin.mumla.location.LocationPermissions;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * One location fix at a time: GPS (and, unless GPS-only, the network provider), refined by
 * {@link FixConverger}, with the cold/outdoor/no-sky timeouts, GNSS satellite monitoring, the fix
 * wakelock and the XTRA / time injection. Main thread.
 */
final class GpsFixAcquirer {
    private static final String TAG = "GpsBeaconManager";

    /** Overall fix timeout, also when the fix is aligned to a heartbeat. */
    static final long GPS_FIX_TIMEOUT_MS = 45 * 1000L;
    static final long GPS_COLD_FIX_TIMEOUT_MS = 90 * 1000L;
    static final long GPS_OUTDOOR_EXTEND_MS = 90 * 1000L;
    // Indoor early abort: if no satellite reached a usable C/N0 this far into a fix, the remaining
    // 20-65s of the 45s/90s window almost never yields a GPS fix, so stop GNSS (and its wakelock) now.
    static final long GPS_NO_SKY_EARLY_ABORT_MS = 25 * 1000L;
    /** Weakest peak C/N0 (dB-Hz) that counts as "some sky visible"; fainter glints cannot be tracked. */
    static final float NO_SKY_MIN_USABLE_CN0 = 20.0f;
    static final long XTRA_INJECTION_INTERVAL_MS = 6 * 3600 * 1000L;
    /** After a heartbeat or PTT the modem stays awake this long, so XTRA downloads cost no extra radio wake-up. */
    static final long MODEM_AWAKE_WINDOW_MS = 10 * 1000L;
    private static final int OUTDOOR_SKY_MIN_SATS = 4;
    private static final float OUTDOOR_SKY_MIN_CN0 = 25.0f;
    private static final float STATIONARY_DISTANCE_METERS = 30.0f;

    static final String SRC_GPS = "GPS";
    static final String SRC_GPS_COARSE = "GPS粗略";
    static final String SRC_NETWORK = "網路定位";
    static final String SRC_LAST_KNOWN = "最後已知";
    static final String SRC_CACHED = "快取定位";
    static final String SRC_WIFI_STATIONARY = "Wi-Fi靜止";

    /** What the acquirer reports back. */
    interface Callbacks {
        boolean isWifiConnected();

        /** A fix to queue for the heartbeat. */
        void onFix(@NonNull Location loc, @NonNull String sourceTag);

        /** A started fix ended (resolved, failed or refused): a pending REPORT_NOW can send now. */
        void onSampleEnded();
    }

    private final Context mContext;
    private final Handler mMainHandler;
    private final BeaconState mState;
    private final Callbacks mCallbacks;

    private volatile boolean mFixInProgress = false;
    private boolean mFixExtended = false;
    private boolean mFixUsesGps = false;
    private long mFixStartedElapsedMs = 0L;
    private LocationListener mActiveListener;
    private Location mActiveNetworkFix;
    private FixConverger mConverger;
    /** Most accurate GPS fix of the active search (the Location behind {@code mConverger.best()}). */
    private Location mBestGpsFix;
    private Runnable mConvergeDeadlineRunnable;
    private Runnable mFixTimeoutRunnable;
    private Runnable mNoSkyEarlyAbortRunnable;
    private PowerManager.WakeLock mFixWakeLock;
    private Object mGnssStatusCallback; // GnssStatus.Callback on API 24+
    private int mPeakVisibleSats = 0;
    private int mPeakUsedSats = 0;
    private int mPeakSignalSats = 0;
    private int mPeakEphSats = 0;
    private float mPeakMaxCn0 = 0f;
    private long mLastWifiReportedFixTimeMs = 0L;

    GpsFixAcquirer(@NonNull Context context, @NonNull Handler mainHandler, @NonNull BeaconState state,
                   @NonNull Callbacks callbacks) {
        mContext = context;
        mMainHandler = mainHandler;
        mState = state;
        mCallbacks = callbacks;
    }

    boolean isFixInProgress() {
        return mFixInProgress;
    }

    /** COARSE is enough for a network-provider fix; the GPS provider itself also needs FINE. */
    boolean hasLocationPermission() {
        return LocationPermissions.hasAny(mContext);
    }

    // ---------------------------------------------------------------------------------------------
    // Pure decisions
    // ---------------------------------------------------------------------------------------------

    /** On Wi-Fi the GPS stays off (the last fix stands for the position) unless REPORT_NOW is pending. */
    static boolean skipGpsOnWifi(boolean wifiConnected, boolean reportNowPending) {
        return wifiConnected && !reportNowPending;
    }

    /** XTRA / time injection must not wake 4G on its own: only on Wi-Fi or right after a heartbeat or PTT. */
    static boolean isModemLikelyAwake(boolean wifiConnected, long nowMs, long lastModemActivityMs) {
        return wifiConnected || (lastModemActivityMs > 0L && nowMs - lastModemActivityMs <= MODEM_AWAKE_WINDOW_MS);
    }

    /** Both arguments are {@code SystemClock.elapsedRealtime()} values, so wall-clock changes cannot skip or stall it. */
    static boolean isXtraInjectionDue(long nowElapsedMs, long lastInjectionElapsedMs) {
        return lastInjectionElapsedMs == BeaconState.NEVER
                || nowElapsedMs - lastInjectionElapsedMs >= XTRA_INJECTION_INTERVAL_MS;
    }

    /**
     * A failed sample counts as "no sky" unless at least one satellite reached a usable C/N0.
     * A single faint glint (e.g. 14 dB-Hz through a window) must not reset the indoor deep backoff.
     */
    static boolean isNoSkySample(int peakSignalSats, float peakMaxCn0) {
        // Written as !(>=) so a NaN C/N0 is treated as no sky.
        return peakSignalSats == 0 || !(peakMaxCn0 >= NO_SKY_MIN_USABLE_CN0);
    }

    /**
     * Early-abort decision taken {@link #GPS_NO_SKY_EARLY_ABORT_MS} into a fix: give up only when the sky is
     * still dark and no coarse GPS fix exists. A network fix does not block the abort (the timeout path uses it).
     */
    static boolean shouldAbortNoSkyEarly(int peakSignalSats, float peakMaxCn0, boolean hasCoarseGpsFix,
                                         boolean fixExtended) {
        return !fixExtended && !hasCoarseGpsFix && isNoSkySample(peakSignalSats, peakMaxCn0);
    }

    /** Protocol source of a fix: 0 = GPS, 1 = coarse GPS (or network), 2 = last known, 3 = Wi-Fi stationary. */
    static int sourceForTag(String sourceTag) {
        if (SRC_GPS.equals(sourceTag)) return 0;
        if (SRC_GPS_COARSE.equals(sourceTag) || SRC_NETWORK.equals(sourceTag)) return 1;
        if (SRC_WIFI_STATIONARY.equals(sourceTag)) return 3;
        return 2;
    }

    // ---------------------------------------------------------------------------------------------
    // XTRA
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    void maybeInjectXtra() {
        long nowMs = SystemClock.elapsedRealtime();
        if (!isXtraInjectionDue(nowMs, mState.lastXtraInjectionMs)) return;
        if (!hasLocationPermission()) return;
        if (!isModemLikelyAwake(mCallbacks.isWifiConnected(), nowMs, mState.lastModemActivityElapsedMs)) {
            return;
        }
        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return;
        } catch (Exception e) {
            return;
        }
        mState.lastXtraInjectionMs = nowMs;
        try {
            lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_time_injection", null);
            lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_xtra_injection", null);
            Log.i(TAG, "Triggered GPS XTRA & time injection.");
        } catch (Exception e) {
            Log.w(TAG, "XTRA/time injection failed: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fix acquisition
    // ---------------------------------------------------------------------------------------------

    /** @param gpsOnly offline: no network location provider, so the sample never uses mobile data */
    @SuppressLint("MissingPermission")
    void sample(String reason, boolean gpsOnly) {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission missing; skipping GPS sample.");
            return;
        }
        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);

        // Never wake hardware GPS while connected to Wi-Fi, except for REPORT_NOW (a fresh fix was asked for)
        boolean onWifi = mCallbacks.isWifiConnected();
        if (skipGpsOnWifi(onWifi, mState.reportNowPending)) {
            mState.wifiStationary = true;
            if (mState.lastAccurateLocation != null) {
                reportWifiStationary(mState.lastAccurateLocation);
            } else {
                Log.i(TAG, "Wi-Fi connected; skipping GPS search.");
            }
            return;
        }
        mState.wifiStationary = onWifi;

        if (mFixInProgress || lm == null) {
            return;
        }

        boolean gpsEnabled = false;
        boolean netEnabled = false;
        // GPS_PROVIDER needs FINE (before Android 12 requesting it with COARSE throws and would
        // cancel the network request too); with COARSE only, fall back to the network provider.
        try {
            gpsEnabled = LocationPermissions.hasFine(mContext) && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Exception ignored) {}
        if (!gpsOnly) {
            try { netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}
        }

        if (!gpsEnabled && !netEnabled) {
            Log.w(TAG, "Both GPS and Network providers disabled; checking lastKnown fallback.");
            Location last = getBestLastKnownLocation(lm);
            if (last != null) {
                mCallbacks.onFix(last, SRC_CACHED);
            }
            return;
        }

        long startedElapsedMs = SystemClock.elapsedRealtime();
        mFixInProgress = true;
        mFixExtended = false;
        mFixUsesGps = gpsEnabled;
        mFixStartedElapsedMs = startedElapsedMs;
        mConverger = new FixConverger(startedElapsedMs);
        mBestGpsFix = null;
        mActiveNetworkFix = null;
        mPeakVisibleSats = 0;
        mPeakUsedSats = 0;
        mPeakSignalSats = 0;
        mPeakEphSats = 0;
        mPeakMaxCn0 = 0f;

        boolean staleEphemeris = mState.isEphemerisStale(SystemClock.elapsedRealtime());
        long timeoutMs = staleEphemeris ? GPS_COLD_FIX_TIMEOUT_MS : GPS_FIX_TIMEOUT_MS;

        Log.i(TAG, "Starting location fix (" + reason + ", gps=" + gpsEnabled + ", net=" + netEnabled
                + ", stale=" + staleEphemeris + ", timeout=" + (timeoutMs / 1000L) + "s, lead="
                + mState.leadTime.leadSeconds() + "s, coldFailures=" + mState.coldFailures + ")");

        acquireFixWakeLock(timeoutMs + 10_000L);

        mActiveListener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null || !mFixInProgress) return;
                if (LocationManager.GPS_PROVIDER.equals(loc.getProvider())) {
                    onGpsFix(loc);
                } else {
                    mActiveNetworkFix = loc;
                }
            }

            @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
            @Override public void onProviderEnabled(String provider) {}
            @Override public void onProviderDisabled(String provider) {}
        };

        try {
            if (gpsEnabled) {
                maybeInjectXtra();
                registerGnssStatusMonitor(lm);
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
            if (netEnabled) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to request location updates: " + e.getMessage());
            cancel();
            mCallbacks.onSampleEnded();
            return;
        }

        mFixTimeoutRunnable = () -> onFixTimeout(lm);
        mMainHandler.postDelayed(mFixTimeoutRunnable, timeoutMs);

        if (gpsEnabled && timeoutMs > GPS_NO_SKY_EARLY_ABORT_MS) {
            mNoSkyEarlyAbortRunnable = () -> {
                mNoSkyEarlyAbortRunnable = null;
                Runnable timeout = mFixTimeoutRunnable;
                if (!mFixInProgress || timeout == null) return;
                if (!shouldAbortNoSkyEarly(mPeakSignalSats, mPeakMaxCn0, mBestGpsFix != null, mFixExtended)) {
                    return;
                }
                Log.i(TAG, "No sky after " + (GPS_NO_SKY_EARLY_ABORT_MS / 1000L) + "s (sig=" + mPeakSignalSats
                        + ", maxCn0=" + Math.round(mPeakMaxCn0) + "); ending GPS fix early.");
                mMainHandler.removeCallbacks(timeout);
                timeout.run();
            };
            mMainHandler.postDelayed(mNoSkyEarlyAbortRunnable, GPS_NO_SKY_EARLY_ABORT_MS);
        }
    }

    /** Every GPS fix goes through the converger; a usable fix ends the search within 8 s. */
    private void onGpsFix(Location loc) {
        FixConverger.Fix fix = new FixConverger.Fix(loc.getTime(), loc.getLatitude(), loc.getLongitude(),
                // A fix without accuracy was always taken as precise; keep that.
                loc.hasAccuracy() ? loc.getAccuracy() : 0f,
                loc.hasAltitude() ? loc.getAltitude() : null,
                FixConverger.SOURCE_GPS);
        FixConverger.Decision decision = mConverger.offer(SystemClock.elapsedRealtime(), fix);
        if (mConverger.best() == fix) {
            mBestGpsFix = new Location(loc);
        }
        if (mConvergeDeadlineRunnable == null && fix.accM() <= FixConverger.USABLE_ACC_M) {
            // The converger only decides when offered a fix; this ends the search if GPS goes quiet.
            mConvergeDeadlineRunnable = () -> {
                mConvergeDeadlineRunnable = null;
                if (mFixInProgress && mBestGpsFix != null) {
                    onFixResolved(mBestGpsFix, SRC_GPS);
                }
            };
            mMainHandler.postDelayed(mConvergeDeadlineRunnable, FixConverger.MAX_WAIT_AFTER_USABLE_MS);
        }
        if (decision == FixConverger.Decision.DONE) {
            onFixResolved(mBestGpsFix, SRC_GPS);
        }
    }

    private void onFixTimeout(LocationManager lm) {
        if (!mFixInProgress) return;
        if (mBestGpsFix != null && isUsableGpsFix(mBestGpsFix)) {
            // Still converging when the overall timeout hit: take the best usable fix.
            onFixResolved(mBestGpsFix, SRC_GPS);
            return;
        }
        // Dynamic open-sky extension: if clearly outdoors with strong satellite signals, extend once by 90s
        if (!mFixExtended && mPeakSignalSats >= OUTDOOR_SKY_MIN_SATS && mPeakMaxCn0 >= OUTDOOR_SKY_MIN_CN0) {
            mFixExtended = true;
            Log.i(TAG, "Outdoor sky detected (sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                    + ", eph=" + mPeakEphSats + "); extending GPS fix by " + (GPS_OUTDOOR_EXTEND_MS / 1000L) + "s.");
            acquireFixWakeLock(GPS_OUTDOOR_EXTEND_MS + 10_000L);
            mMainHandler.postDelayed(mFixTimeoutRunnable, GPS_OUTDOOR_EXTEND_MS);
            return;
        }
        if (mBestGpsFix != null) {
            onFixResolved(mBestGpsFix, SRC_GPS_COARSE);
        } else if (mActiveNetworkFix != null) {
            mState.coldFailures++;
            updateNoSkyFailureCount();
            onFixResolved(mActiveNetworkFix, SRC_NETWORK);
        } else {
            mState.coldFailures++;
            updateNoSkyFailureCount();
            Location fallback = getBestLastKnownLocation(lm);
            if (fallback != null) {
                onFixResolved(fallback, SRC_LAST_KNOWN);
            } else {
                Log.w(TAG, "GPS fix timed out with no fallback (coldFailures=" + mState.coldFailures
                        + ", noSkyFailures=" + mState.noSkyFailures
                        + ", sats=" + mPeakUsedSats + "/" + mPeakVisibleSats
                        + ", sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                        + ", eph=" + mPeakEphSats + ")");
                TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
                telemetry.incrementCounter(TelemetryCodes.GPS_TIMEOUT_TOTAL);
                telemetry.recordEvent(TelemetryCodes.EVENT_SYS_GPS_TIMEOUT, mState.coldFailures, mPeakVisibleSats);
                boolean usedGps = mFixUsesGps;
                cancel();
                if (usedGps) {
                    mState.leadTime.onTimeout();
                }
                mCallbacks.onSampleEnded();
            }
        }
    }

    private static boolean isUsableGpsFix(Location loc) {
        return !loc.hasAccuracy() || loc.getAccuracy() <= FixConverger.USABLE_ACC_M;
    }

    private void updateNoSkyFailureCount() {
        if (isNoSkySample(mPeakSignalSats, mPeakMaxCn0)) {
            mState.noSkyFailures++;
        } else {
            mState.noSkyFailures = 0;
        }
    }

    private void acquireFixWakeLock(long maxDurationMs) {
        releaseFixWakeLock();
        try {
            PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mFixWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:GpsBeaconFix");
                mFixWakeLock.setReferenceCounted(false);
                mFixWakeLock.acquire(maxDurationMs);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire GPS WakeLock: " + e.getMessage());
        }
    }

    private void releaseFixWakeLock() {
        if (mFixWakeLock != null) {
            try {
                if (mFixWakeLock.isHeld()) {
                    mFixWakeLock.release();
                }
            } catch (Exception ignored) {}
            mFixWakeLock = null;
        }
    }

    @SuppressLint("MissingPermission")
    private void registerGnssStatusMonitor(LocationManager lm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            GnssStatus.Callback cb = new GnssStatus.Callback() {
                @Override
                public void onSatelliteStatusChanged(GnssStatus status) {
                    int count = status.getSatelliteCount();
                    int used = 0;
                    int sig = 0;
                    int eph = 0;
                    float maxCn0 = 0f;
                    for (int i = 0; i < count; i++) {
                        if (status.usedInFix(i)) used++;
                        if (status.hasEphemerisData(i)) eph++;
                        float cn0 = status.getCn0DbHz(i);
                        if (cn0 > 0f) {
                            sig++;
                            if (cn0 > maxCn0) maxCn0 = cn0;
                        }
                    }
                    if (count > mPeakVisibleSats) mPeakVisibleSats = count;
                    if (used > mPeakUsedSats) mPeakUsedSats = used;
                    if (sig > mPeakSignalSats) mPeakSignalSats = sig;
                    if (eph > mPeakEphSats) mPeakEphSats = eph;
                    if (maxCn0 > mPeakMaxCn0) mPeakMaxCn0 = maxCn0;
                }
            };
            lm.registerGnssStatusCallback(cb, mMainHandler);
            mGnssStatusCallback = cb;
        } catch (Exception ignored) {}
    }

    private void unregisterGnssStatusMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mGnssStatusCallback == null) return;
        try {
            LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                lm.unregisterGnssStatusCallback((GnssStatus.Callback) mGnssStatusCallback);
            }
        } catch (Exception ignored) {}
        mGnssStatusCallback = null;
    }

    private void onFixResolved(Location loc, String sourceTag) {
        long fixDurationMs = mFixStartedElapsedMs > 0L
                ? Math.max(0L, SystemClock.elapsedRealtime() - mFixStartedElapsedMs) : 0L;
        boolean usedGps = mFixUsesGps;
        int usedSats = mPeakUsedSats;
        int visibleSats = mPeakVisibleSats;
        int sigSats = mPeakSignalSats;
        int ephSats = mPeakEphSats;
        int maxCn0 = Math.round(mPeakMaxCn0);
        cancel();

        if (usedGps) {
            if (SRC_GPS.equals(sourceTag)) {
                mState.leadTime.onFixTook((int) ((fixDurationMs + 999L) / 1000L));
            } else {
                mState.leadTime.onTimeout();
            }
        }

        TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
        telemetry.incrementCounter(TelemetryCodes.GPS_SAMPLE_TOTAL);
        if (fixDurationMs > 0L) {
            telemetry.recordLatencyMs(TelemetryCodes.GPS_FIX_DURATION_MS, fixDurationMs);
        }

        Log.i(TAG, "Location resolved via " + sourceTag
                + " (acc=" + (loc.hasAccuracy() ? Math.round(loc.getAccuracy()) + "m" : "n/a")
                + ", took=" + (fixDurationMs / 1000L) + "s, sats=" + usedSats + "/" + visibleSats
                + ", sig=" + sigSats + ", maxCn0=" + maxCn0 + ", eph=" + ephSats
                + ", nextLead=" + mState.leadTime.leadSeconds() + "s)");
        if (SRC_GPS.equals(sourceTag) || SRC_GPS_COARSE.equals(sourceTag)) {
            mState.coldFailures = 0;
            mState.noSkyFailures = 0;
            if (mState.lastAccurateLocation != null) {
                float dist = mState.lastAccurateLocation.distanceTo(loc);
                mState.outdoorStationary = dist < STATIONARY_DISTANCE_METERS;
            } else {
                mState.outdoorStationary = false;
            }
            mState.lastAccurateLocation = new Location(loc);
            mState.lastGpsFixElapsedMs = SystemClock.elapsedRealtime();
        }
        mCallbacks.onFix(loc, sourceTag);
        mCallbacks.onSampleEnded();
    }

    /** Stops the running fix (listeners, GNSS monitor, timers, wakelock). */
    @SuppressLint("MissingPermission")
    void cancel() {
        mFixInProgress = false;
        mFixUsesGps = false;
        mFixStartedElapsedMs = 0L;
        if (mFixTimeoutRunnable != null) {
            mMainHandler.removeCallbacks(mFixTimeoutRunnable);
            mFixTimeoutRunnable = null;
        }
        if (mNoSkyEarlyAbortRunnable != null) {
            mMainHandler.removeCallbacks(mNoSkyEarlyAbortRunnable);
            mNoSkyEarlyAbortRunnable = null;
        }
        if (mConvergeDeadlineRunnable != null) {
            mMainHandler.removeCallbacks(mConvergeDeadlineRunnable);
            mConvergeDeadlineRunnable = null;
        }
        unregisterGnssStatusMonitor();
        if (mActiveListener != null) {
            try {
                LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(mActiveListener);
            } catch (Exception ignored) {}
            mActiveListener = null;
        }
        mActiveNetworkFix = null;
        mConverger = null;
        mBestGpsFix = null;
        releaseFixWakeLock();
    }

    @SuppressLint("MissingPermission")
    private Location getBestLastKnownLocation(LocationManager lm) {
        Location best = null;
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location cand = lm.getLastKnownLocation(p);
                if (cand != null && (best == null || cand.getTime() > best.getTime())) {
                    best = cand;
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    /** On Wi-Fi the last GPS fix stands for the position; queue it once, not every 30 minutes. */
    private void reportWifiStationary(Location loc) {
        if (loc.getTime() == mLastWifiReportedFixTimeMs) {
            Log.d(TAG, "Wi-Fi stationary: last GPS fix already queued.");
            return;
        }
        mLastWifiReportedFixTimeMs = loc.getTime();
        mCallbacks.onFix(loc, SRC_WIFI_STATIONARY);
    }
}
