package se.lublin.mumla.service;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.IUser;
import se.lublin.mumla.Settings;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.util.HttpConnectionUtils;
import se.lublin.mumla.util.RemoteLogUploader;

/**
 * Lightweight, low-power GPS beacon uploader for ski walkie-talkies.
 *
 * Architecture (decoupled from Mumble voice chat):
 * 1. Samples GPS (with Network fallback, XTRA injection, GNSS open-sky dynamic extend,
 *    and Wi-Fi zero-GPS power saving) at adaptive intervals.
 * 2. Persists up to 30 unsent track points in SharedPreferences off the main thread,
 *    tagged with monotonic seqIds so concurrent queue overflow never deletes newly added points.
 * 3. HTTP POSTs batched JSON points + optional compact telemetry metrics directly to
 *    <hubUrl>/gps with X-Mumla-Token so phones can view live markers, tracks, & health.
 */
public class GpsBeaconManager {
    private static final String TAG = "GpsBeaconManager";

    public static final long BEACON_INTERVAL_MS = 60 * 1000L;
    public static final long STATIONARY_OUTDOOR_INTERVAL_MS = 5 * 60 * 1000L;
    public static final long STATIONARY_WIFI_DEEP_INTERVAL_MS = 30 * 60 * 1000L;
    public static final long LOW_BATTERY_INTERVAL_MS = 5 * 60 * 1000L;
    public static final long CRITICAL_BATTERY_INTERVAL_MS = 30 * 60 * 1000L;
    public static final long COLD_BACKOFF_STEP_MS = 5 * 60 * 1000L;
    public static final long MAX_COLD_BACKOFF_INTERVAL_MS = 15 * 60 * 1000L;
    public static final long INDOOR_DEEP_BACKOFF_INTERVAL_MS = 30 * 60 * 1000L;
    private static final int INDOOR_NO_SKY_DEEP_THRESHOLD = 4;
    /** Weakest peak C/N0 (dB-Hz) that counts as "some sky visible"; fainter glints cannot be tracked. */
    static final float NO_SKY_MIN_USABLE_CN0 = 20.0f;
    public static final long XTRA_INJECTION_INTERVAL_MS = 6 * 3600 * 1000L;
    public static final long EPHEMERIS_STALE_MS = 2 * 3600 * 1000L;
    public static final long INITIAL_DELAY_MS = 15 * 1000L;
    public static final long WIFI_LOST_RETRY_DELAY_MS = 10 * 1000L;
    public static final long PTT_WAKE_COOLDOWN_MS = 2 * 60 * 1000L;
    public static final long GPS_FIX_TIMEOUT_MS = 45 * 1000L;
    public static final long GPS_COLD_FIX_TIMEOUT_MS = 90 * 1000L;
    public static final long GPS_OUTDOOR_EXTEND_MS = 90 * 1000L;
    // Indoor early abort: if no satellite reached a usable C/N0 this far into a fix, the remaining
    // 20-65s of the 45s/90s window almost never yields a GPS fix, so stop GNSS (and its wakelock) now.
    public static final long GPS_NO_SKY_EARLY_ABORT_MS = 25 * 1000L;
    private static final int OUTDOOR_SKY_MIN_SATS = 4;
    private static final float OUTDOOR_SKY_MIN_CN0 = 25.0f;
    private static final float STATIONARY_DISTANCE_METERS = 30.0f;
    private static final int MAX_PENDING_QUEUE = 30;
    private static final String MASKED_BSSID = "02:00:00:00:00:00";

    private static final String PREFS_NAME = "mumla_gps_beacon_prefs";
    private static final String KEY_PENDING_QUEUE = "pending_gps_points_v2";

    private static final class QueuedPoint {
        final long seqId;
        final JSONObject payload;

        QueuedPoint(long seqId, JSONObject payload) {
            this.seqId = seqId;
            this.payload = payload;
        }
    }

    private static volatile GpsBeaconManager sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mMainHandler;

    private final Object mQueueLock = new Object();
    private final Object mFlushLock = new Object();
    private final List<QueuedPoint> mPendingQueue = new ArrayList<>();
    private long mNextSeqId = 1L;
    private volatile boolean mQueueLoaded = false;

    private volatile MumlaService mService;
    private boolean mStarted = false;

    private Location mLastAccurateLocation;
    private long mLastGpsFixElapsedMs = 0L;
    private int mConsecutiveColdFailures = 0;
    private int mConsecutiveNoSkyFailures = 0;
    private long mScheduledIntervalMs = 0L;
    private long mLastXtraInjectionMs = 0L;
    private long mLastPttWakeElapsedMs = 0L;
    private boolean mOutdoorStationary = false;
    private boolean mWifiStationary = false;
    private volatile boolean mHadWifi = false;
    private boolean mHasLastFallback = false;
    private double mLastFallbackLat = 0.0;
    private double mLastFallbackLng = 0.0;
    private int mLastFallbackBat = -1;
    private boolean mLastFallbackCharging = false;

    private volatile int mLatestBatteryPercent = 100;
    private volatile boolean mLatestIsCharging = false;

    private volatile boolean mFixInProgress = false;
    private boolean mFixExtended = false;
    private long mFixStartedElapsedMs = 0L;
    private String mPendingImmediateReason = null;
    private LocationListener mActiveListener;
    private Location mActiveNetworkFix;
    private Location mActiveCoarseGpsFix;
    private Runnable mFixTimeoutRunnable;
    private Runnable mNoSkyEarlyAbortRunnable;
    private PowerManager.WakeLock mFixWakeLock;
    private Object mGnssStatusCallback; // GnssStatus.Callback on API 24+
    private int mPeakVisibleSats = 0;
    private int mPeakUsedSats = 0;
    private int mPeakSignalSats = 0;
    private int mPeakEphSats = 0;
    private float mPeakMaxCn0 = 0f;
    private ConnectivityManager.NetworkCallback mWifiNetworkCallback;
    private ConnectivityManager.NetworkCallback mInternetNetworkCallback;

    private final Runnable mWifiLostRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mStarted || isWifiConnected()) return;
            mHadWifi = false;
            Log.i(TAG, "Wi-Fi lost for 10s (likely moved outdoors); resetting backoff and triggering GPS fix.");
            mConsecutiveColdFailures = 0;
            mConsecutiveNoSkyFailures = 0;
            mWifiStationary = false;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = 0L;
            }
            mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
            mMainHandler.post(mPeriodicBeaconRunnable);
        }
    };

    private final Runnable mPeriodicBeaconRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mStarted) return;
            performLocationSample(false, null);
            long nextIntervalMs = computeNextBeaconIntervalMs();
            mScheduledIntervalMs = nextIntervalMs;
            Log.i(TAG, "Next GPS sample scheduled in " + (nextIntervalMs / 60000L) + "m.");
            mMainHandler.postDelayed(this, nextIntervalMs);
        }
    };

    public static GpsBeaconManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (GpsBeaconManager.class) {
                if (sInstance == null) {
                    sInstance = new GpsBeaconManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private GpsBeaconManager(Context context) {
        mContext = context;
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        mMainHandler = AppExecutors.mainHandler();
        AppExecutors.io().execute(this::ensureQueueLoadedSync);
    }

    public synchronized void start(MumlaService service) {
        mService = service;
        if (mStarted) {
            return;
        }
        mStarted = true;
        mHadWifi = isWifiConnected();
        registerNetworkCallbacks();
        int queuedCount;
        synchronized (mQueueLock) {
            queuedCount = mPendingQueue.size();
        }
        Log.i(TAG, "GpsBeaconManager started (HTTP Hub mode, queued=" + queuedCount + ", wifi=" + mHadWifi + ")");
        mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
        mMainHandler.postDelayed(mPeriodicBeaconRunnable, INITIAL_DELAY_MS);
        flushPendingQueueAsync();
    }

    public synchronized void stop() {
        if (!mStarted) return;
        mStarted = false;
        unregisterNetworkCallbacks();
        mMainHandler.removeCallbacksAndMessages(null);
        cancelActiveFix();
        mScheduledIntervalMs = 0L;
        mService = null;
        Log.i(TAG, "GpsBeaconManager stopped.");
    }

    private void registerNetworkCallbacks() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            NetworkRequest wifiReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            mWifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    mHadWifi = true;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.post(() -> {
                        if (!mStarted) return;
                        mWifiStationary = true;
                        if (mFixInProgress) {
                            Log.i(TAG, "Wi-Fi connected; cancelling active GPS fix.");
                            cancelActiveFix();
                        }
                    });
                }

                @Override
                public void onLost(Network network) {
                    if (!mStarted || !mHadWifi) return;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.postDelayed(mWifiLostRunnable, WIFI_LOST_RETRY_DELAY_MS);
                }
            };
            cm.registerNetworkCallback(wifiReq, mWifiNetworkCallback);

            NetworkRequest internetReq = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            mInternetNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (!mStarted) return;
                    boolean hasPending;
                    synchronized (mQueueLock) {
                        hasPending = !mPendingQueue.isEmpty();
                    }
                    if (hasPending) {
                        flushPendingQueueAsync();
                    }
                    // Also trigger pending crash report upload when connectivity returns
                    RemoteLogUploader.uploadPendingCrashIfAny(mContext);
                }
            };
            cm.registerNetworkCallback(internetReq, mInternetNetworkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Failed to register network callbacks: " + e.getMessage());
        }
    }

    private void unregisterNetworkCallbacks() {
        ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (mWifiNetworkCallback != null) {
            try {
                if (cm != null) cm.unregisterNetworkCallback(mWifiNetworkCallback);
            } catch (Exception ignored) {}
            mWifiNetworkCallback = null;
        }
        if (mInternetNetworkCallback != null) {
            try {
                if (cm != null) cm.unregisterNetworkCallback(mInternetNetworkCallback);
            } catch (Exception ignored) {}
            mInternetNetworkCallback = null;
        }
    }

    private boolean isEphemerisStale() {
        return mLastAccurateLocation == null
                || mLastGpsFixElapsedMs == 0L
                || (SystemClock.elapsedRealtime() - mLastGpsFixElapsedMs) >= EPHEMERIS_STALE_MS;
    }

    private boolean isWifiConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null
                        && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return getCurrentWifiBssid() != null;
    }

    public void onServerSynchronized() {
        flushPendingQueueAsync();
    }

    public void updateBatteryStatus(int percent, boolean isCharging) {
        mLatestBatteryPercent = percent;
        mLatestIsCharging = isCharging;
    }

    public void triggerImmediateBeacon(String reasonTag) {
        if (!mStarted) return;
        Log.i(TAG, "Immediate GPS beacon requested: " + reasonTag);
        mMainHandler.post(() -> performLocationSample(true, reasonTag));
    }

    /**
     * If GPS is currently in indoor/cold-failure backoff on 4G, a PTT transmission
     * signals the user is actively operating the walkie-talkie: reset backoff and
     * immediately attempt a GPS fix (throttled by a 2-minute cooldown).
     */
    public void onPttActivity() {
        if (!mStarted) return;
        mMainHandler.post(() -> {
            if (!mStarted || mFixInProgress || mConsecutiveColdFailures <= 0) return;
            if (isWifiConnected()) return;
            long now = SystemClock.elapsedRealtime();
            if (mLastPttWakeElapsedMs > 0L && (now - mLastPttWakeElapsedMs) < PTT_WAKE_COOLDOWN_MS) {
                return;
            }
            mLastPttWakeElapsedMs = now;
            Log.i(TAG, "PTT activity during GPS backoff (coldFailures=" + mConsecutiveColdFailures
                    + "); resetting backoff and starting GPS fix immediately.");
            mConsecutiveColdFailures = 0;
            mConsecutiveNoSkyFailures = 0;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = 0L;
            }
            mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
            mMainHandler.post(mPeriodicBeaconRunnable);
        });
    }

    public String getConnectedUserName() {
        MumlaService service = mService;
        try {
            if (service != null && service.isConnected()) {
                IUser self = service.HumlaSession().getSessionUser();
                if (self != null && self.getName() != null && !self.getName().trim().isEmpty()) {
                    return self.getName().trim();
                }
            }
        } catch (Exception ignored) {}
        try {
            if (service != null && service.getTargetServer() != null) {
                String u = service.getTargetServer().getUsername();
                if (u != null && !u.trim().isEmpty()) return u.trim();
            }
        } catch (Exception ignored) {}
        String def = Settings.getInstance(mContext).getDefaultUsername();
        return (def != null && !def.trim().isEmpty()) ? def.trim() : "WalkieTalkie";
    }

    private long computeNextBeaconIntervalMs() {
        if (!mLatestIsCharging && mLatestBatteryPercent <= 10) {
            return CRITICAL_BATTERY_INTERVAL_MS;
        }
        if (mWifiStationary) {
            return STATIONARY_WIFI_DEEP_INTERVAL_MS;
        }
        if (mConsecutiveNoSkyFailures >= INDOOR_NO_SKY_DEEP_THRESHOLD) {
            return INDOOR_DEEP_BACKOFF_INTERVAL_MS;
        }
        if (mConsecutiveColdFailures > 0) {
            return Math.min(COLD_BACKOFF_STEP_MS * mConsecutiveColdFailures, MAX_COLD_BACKOFF_INTERVAL_MS);
        }
        if (!mLatestIsCharging && mLatestBatteryPercent <= 20) {
            return LOW_BATTERY_INTERVAL_MS;
        }
        if (mOutdoorStationary) {
            return STATIONARY_OUTDOOR_INTERVAL_MS;
        }
        return BEACON_INTERVAL_MS;
    }

    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private String getCurrentWifiBssid() {
        try {
            WifiManager wm = (WifiManager) mContext.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return null;
            String bssid = info.getBSSID();
            if (bssid == null || bssid.isEmpty() || MASKED_BSSID.equals(bssid)) return null;
            return bssid;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressLint("MissingPermission")
    private void performLocationSample(boolean forceImmediate, String reasonTag) {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission missing; skipping GPS sample.");
            return;
        }

        // Never wake hardware GPS while connected to Wi-Fi
        if (isWifiConnected()) {
            mWifiStationary = true;
            if (mLastAccurateLocation != null) {
                enqueueAndUpload(mLastAccurateLocation, "Wi-Fi靜止", reasonTag);
            } else {
                Log.i(TAG, "Wi-Fi connected; skipping GPS search.");
            }
            return;
        }
        mWifiStationary = false;

        if (mFixInProgress) {
            if (reasonTag != null && !reasonTag.isEmpty()) {
                mPendingImmediateReason = reasonTag;
            }
            return;
        }

        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;

        boolean gpsEnabled = false;
        boolean netEnabled = false;
        try { gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
        try { netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}

        if (!gpsEnabled && !netEnabled) {
            Log.w(TAG, "Both GPS and Network providers disabled; checking lastKnown fallback.");
            Location last = getBestLastKnownLocation(lm);
            if (last != null) {
                enqueueAndUpload(last, "快取定位", reasonTag);
            }
            return;
        }

        mFixInProgress = true;
        mFixExtended = false;
        mFixStartedElapsedMs = SystemClock.elapsedRealtime();
        mPendingImmediateReason = reasonTag;
        mActiveNetworkFix = null;
        mActiveCoarseGpsFix = null;
        mPeakVisibleSats = 0;
        mPeakUsedSats = 0;
        mPeakSignalSats = 0;
        mPeakEphSats = 0;
        mPeakMaxCn0 = 0f;

        boolean staleEphemeris = isEphemerisStale();
        long timeoutMs = staleEphemeris ? GPS_COLD_FIX_TIMEOUT_MS : GPS_FIX_TIMEOUT_MS;

        Log.i(TAG, "Starting location fix (gps=" + gpsEnabled + ", net=" + netEnabled
                + ", wifi=false, stale=" + staleEphemeris
                + ", timeout=" + (timeoutMs / 1000L) + "s, coldFailures=" + mConsecutiveColdFailures + ")");

        acquireFixWakeLock(timeoutMs + 10_000L);

        mActiveListener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                if (LocationManager.GPS_PROVIDER.equals(loc.getProvider())) {
                    if (loc.hasAccuracy() && loc.getAccuracy() > 120f) {
                        if (mActiveCoarseGpsFix == null || loc.getAccuracy() < mActiveCoarseGpsFix.getAccuracy()) {
                            mActiveCoarseGpsFix = loc;
                        }
                        return;
                    }
                    onFixResolved(loc, "GPS", mPendingImmediateReason);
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
                long nowMs = System.currentTimeMillis();
                if (nowMs - mLastXtraInjectionMs >= XTRA_INJECTION_INTERVAL_MS) {
                    mLastXtraInjectionMs = nowMs;
                    try {
                        lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_time_injection", null);
                        lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_xtra_injection", null);
                        Log.i(TAG, "Triggered GPS XTRA & time injection.");
                    } catch (Exception e) {
                        Log.w(TAG, "XTRA/time injection failed: " + e.getMessage());
                    }
                }
                registerGnssStatusMonitor(lm);
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
            if (netEnabled) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to request location updates: " + e.getMessage());
            cancelActiveFix();
            return;
        }

        mFixTimeoutRunnable = () -> {
            if (!mFixInProgress) return;
            // Dynamic open-sky extension: if clearly outdoors with strong satellite signals, extend once by 90s
            if (!mFixExtended && mPeakSignalSats >= OUTDOOR_SKY_MIN_SATS && mPeakMaxCn0 >= OUTDOOR_SKY_MIN_CN0) {
                mFixExtended = true;
                Log.i(TAG, "Outdoor sky detected (sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                        + ", eph=" + mPeakEphSats + "); extending GPS fix by " + (GPS_OUTDOOR_EXTEND_MS / 1000L) + "s.");
                acquireFixWakeLock(GPS_OUTDOOR_EXTEND_MS + 10_000L);
                mMainHandler.postDelayed(mFixTimeoutRunnable, GPS_OUTDOOR_EXTEND_MS);
                return;
            }
            String effectiveReason = mPendingImmediateReason;
            final long fixStartedElapsedMs = mFixStartedElapsedMs;
            if (mActiveCoarseGpsFix != null) {
                // Successful (coarse) fix: onFixResolved owns any rescheduling on this path.
                onFixResolved(mActiveCoarseGpsFix, "GPS粗略", effectiveReason);
                return;
            } else if (mActiveNetworkFix != null) {
                mConsecutiveColdFailures++;
                updateNoSkyFailureCount();
                onFixResolved(mActiveNetworkFix, "網路定位", effectiveReason);
            } else {
                mConsecutiveColdFailures++;
                updateNoSkyFailureCount();
                Location fallback = getBestLastKnownLocation(lm);
                if (fallback != null) {
                    onFixResolved(fallback, "最後已知", effectiveReason);
                } else {
                    Log.w(TAG, "GPS fix timed out with no fallback (coldFailures=" + mConsecutiveColdFailures
                            + ", noSkyFailures=" + mConsecutiveNoSkyFailures
                            + ", sats=" + mPeakUsedSats + "/" + mPeakVisibleSats
                            + ", sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                            + ", eph=" + mPeakEphSats + ")");
                    TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
                    telemetry.incrementCounter("gps_timeout_total");
                    telemetry.recordEvent(TelemetryStore.EVENT_SYS_GPS_TIMEOUT, mConsecutiveColdFailures, mPeakVisibleSats);
                    cancelActiveFix();
                }
            }
            rescheduleIfBackoffGrew(fixStartedElapsedMs);
        };
        mMainHandler.postDelayed(mFixTimeoutRunnable, timeoutMs);

        if (gpsEnabled && timeoutMs > GPS_NO_SKY_EARLY_ABORT_MS) {
            mNoSkyEarlyAbortRunnable = () -> {
                mNoSkyEarlyAbortRunnable = null;
                Runnable timeout = mFixTimeoutRunnable;
                if (!mFixInProgress || timeout == null) return;
                if (!shouldAbortNoSkyEarly(mPeakSignalSats, mPeakMaxCn0, mActiveCoarseGpsFix != null, mFixExtended)) {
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

    private void updateNoSkyFailureCount() {
        if (isNoSkySample(mPeakSignalSats, mPeakMaxCn0)) {
            mConsecutiveNoSkyFailures++;
        } else {
            mConsecutiveNoSkyFailures = 0;
        }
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

    /**
     * The periodic runnable computes its next interval while the fix is still in flight, so the
     * failure counters it sees lag one sample. After a failed fix settles, if the backoff interval
     * grew, push the pending sample out to (fix start + new interval). A shrinking interval is left
     * alone: resets (GPS recovery, PTT, Wi-Fi lost) already reschedule, and keeping the longer wait
     * never causes back-to-back searches.
     */
    private void rescheduleIfBackoffGrew(long fixStartedElapsedMs) {
        if (!mStarted) return;
        long nextIntervalMs = computeNextBeaconIntervalMs();
        long delayMs = computeBackoffRescheduleDelayMs(mScheduledIntervalMs, nextIntervalMs,
                fixStartedElapsedMs, SystemClock.elapsedRealtime());
        if (delayMs < 0L) return;
        mScheduledIntervalMs = nextIntervalMs;
        Log.i(TAG, "Backoff grew after sample (coldFailures=" + mConsecutiveColdFailures
                + ", noSkyFailures=" + mConsecutiveNoSkyFailures + "); next GPS sample in "
                + (delayMs / 60000L) + "m (interval " + (nextIntervalMs / 60000L) + "m).");
        mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
        mMainHandler.postDelayed(mPeriodicBeaconRunnable, delayMs);
    }

    /**
     * Returns the delay until the next periodic sample, or -1 when no reschedule is needed.
     * Only reschedules when the interval grew, anchored at the start of the fix that just ended,
     * and never sooner than {@link #BEACON_INTERVAL_MS}.
     */
    static long computeBackoffRescheduleDelayMs(long scheduledIntervalMs, long nextIntervalMs,
                                                long fixStartedElapsedMs, long nowElapsedMs) {
        if (scheduledIntervalMs <= 0L || nextIntervalMs <= scheduledIntervalMs) return -1L;
        long elapsedMs = fixStartedElapsedMs > 0L ? Math.max(0L, nowElapsedMs - fixStartedElapsedMs) : 0L;
        return Math.max(BEACON_INTERVAL_MS, nextIntervalMs - elapsedMs);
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

    private void onFixResolved(Location loc, String sourceTag, String reasonTag) {
        boolean wasColdBackoff = (mConsecutiveColdFailures > 0);
        long fixDurationMs = mFixStartedElapsedMs > 0L
                ? Math.max(0L, SystemClock.elapsedRealtime() - mFixStartedElapsedMs) : 0L;
        int usedSats = mPeakUsedSats;
        int visibleSats = mPeakVisibleSats;
        int sigSats = mPeakSignalSats;
        int ephSats = mPeakEphSats;
        int maxCn0 = Math.round(mPeakMaxCn0);
        cancelActiveFix();

        TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
        telemetry.incrementCounter("gps_sample_total");
        if (fixDurationMs > 0L) {
            telemetry.recordLatencyMs("gps_fix_duration_ms", fixDurationMs);
        }

        Log.i(TAG, "Location resolved via " + sourceTag
                + " (acc=" + (loc.hasAccuracy() ? Math.round(loc.getAccuracy()) + "m" : "n/a")
                + ", sats=" + usedSats + "/" + visibleSats
                + ", sig=" + sigSats + ", maxCn0=" + maxCn0 + ", eph=" + ephSats + ")");
        if ("GPS".equals(sourceTag) || "GPS粗略".equals(sourceTag)) {
            mConsecutiveColdFailures = 0;
            mConsecutiveNoSkyFailures = 0;
            if (mLastAccurateLocation != null) {
                float dist = mLastAccurateLocation.distanceTo(loc);
                mOutdoorStationary = dist < STATIONARY_DISTANCE_METERS;
            } else {
                mOutdoorStationary = false;
            }
            mLastAccurateLocation = new Location(loc);
            mLastGpsFixElapsedMs = SystemClock.elapsedRealtime();
            if (wasColdBackoff && mStarted) {
                long nextIntervalMs = computeNextBeaconIntervalMs();
                Log.i(TAG, "Recovered from cold backoff; rescheduling next GPS sample in " + (nextIntervalMs / 60000L) + "m.");
                mScheduledIntervalMs = nextIntervalMs;
                mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
                mMainHandler.postDelayed(mPeriodicBeaconRunnable, nextIntervalMs);
            }
        }
        enqueueAndUpload(loc, sourceTag, reasonTag);
    }

    @SuppressLint("MissingPermission")
    private void cancelActiveFix() {
        mFixInProgress = false;
        mFixStartedElapsedMs = 0L;
        mPendingImmediateReason = null;
        if (mFixTimeoutRunnable != null) {
            mMainHandler.removeCallbacks(mFixTimeoutRunnable);
            mFixTimeoutRunnable = null;
        }
        if (mNoSkyEarlyAbortRunnable != null) {
            mMainHandler.removeCallbacks(mNoSkyEarlyAbortRunnable);
            mNoSkyEarlyAbortRunnable = null;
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
        mActiveCoarseGpsFix = null;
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

    private void enqueueAndUpload(Location loc, String sourceTag, String reasonTag) {
        final String user = getConnectedUserName();
        final double lat = loc.getLatitude();
        final double lng = loc.getLongitude();
        final long ts = System.currentTimeMillis();
        final int bat = mLatestBatteryPercent;
        final boolean charging = mLatestIsCharging;
        final boolean hasAlt = loc.hasAltitude();
        final double alt = hasAlt ? loc.getAltitude() : 0.0;
        final boolean hasAcc = loc.hasAccuracy();
        final float acc = hasAcc ? loc.getAccuracy() : 0f;

        if ("最後已知".equals(sourceTag) && (reasonTag == null || reasonTag.isEmpty())) {
            if (mHasLastFallback
                    && Math.abs(lat - mLastFallbackLat) < 1e-5
                    && Math.abs(lng - mLastFallbackLng) < 1e-5
                    && bat == mLastFallbackBat
                    && charging == mLastFallbackCharging) {
                Log.d(TAG, "Skipping duplicate 最後已知 beacon (same coords & battery=" + bat + "%)");
                return;
            }
            mHasLastFallback = true;
            mLastFallbackLat = lat;
            mLastFallbackLng = lng;
            mLastFallbackBat = bat;
            mLastFallbackCharging = charging;
        } else if ("GPS".equals(sourceTag) || "GPS粗略".equals(sourceTag)) {
            mHasLastFallback = false;
        }

        // Perform JSON serialization, SharedPreferences persistence, and HTTP upload off the main thread
        AppExecutors.io().execute(() -> {
            ensureQueueLoadedSync();

            JSONObject point = new JSONObject();
            try {
                point.put("user", user);
                point.put("lat", lat);
                point.put("lng", lng);
                point.put("ts", ts);
                point.put("bat", bat);
                point.put("charging", charging);
                point.put("src", sourceTag);
                if (hasAlt) point.put("alt", alt);
                if (hasAcc) point.put("acc", acc);
                if (reasonTag != null && !reasonTag.isEmpty()) point.put("note", reasonTag);
            } catch (Exception e) {
                return;
            }

            synchronized (mQueueLock) {
                long seqId = mNextSeqId++;
                mPendingQueue.add(new QueuedPoint(seqId, point));
                while (mPendingQueue.size() > MAX_PENDING_QUEUE) {
                    mPendingQueue.remove(0);
                    TelemetryStore.getInstance(mContext).incrementCounter("gps_queue_dropped_total");
                }
                savePendingQueueLocked();
            }

            flushPendingQueueSync();
        });
    }

    private void flushPendingQueueAsync() {
        AppExecutors.io().execute(this::flushPendingQueueSync);
    }

    private void flushPendingQueueSync() {
        synchronized (mFlushLock) {
            ensureQueueLoadedSync();

            List<QueuedPoint> batch;
            synchronized (mQueueLock) {
                if (mPendingQueue.isEmpty()) return;
                batch = new ArrayList<>(mPendingQueue);
            }

            Settings settings = Settings.getInstance(mContext);
            String hubUrl = settings.getHubUrl();
            if (hubUrl == null || hubUrl.trim().isEmpty()) {
                Log.w(TAG, "Hub URL not configured; keeping " + batch.size() + " GPS point(s) queued.");
                return;
            }
            String endpoint = HttpConnectionUtils.buildHubEndpoint(hubUrl, "/gps");
            String token = settings.getHubToken();

            HttpURLConnection conn = null;
            try {
                JSONArray pointsArr = new JSONArray();
                Set<Long> uploadedSeqIds = new HashSet<>(batch.size());
                for (QueuedPoint qp : batch) {
                    pointsArr.put(qp.payload);
                    uploadedSeqIds.add(qp.seqId);
                }

                // Attach compact TelemetryStore + HumlaCoreMetrics piggyback payload (< 400 bytes)
                JSONObject envelope = new JSONObject();
                envelope.put("points", pointsArr);
                JSONObject metricsJson = TelemetryStore.getInstance(mContext).toMetricsJson(snapshotCoreMetrics());
                if (metricsJson.length() > 0) {
                    envelope.put("metrics", metricsJson);
                }
                byte[] body = envelope.toString().getBytes(StandardCharsets.UTF_8);

                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(12000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                HttpConnectionUtils.applyHubToken(conn, token);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }

                int code = conn.getResponseCode();
                HttpConnectionUtils.drainResponseQuietly(conn, code);
                if (code >= 200 && code < 300) {
                    synchronized (mQueueLock) {
                        // Remove ONLY items whose monotonic seqId was actually uploaded,
                        // preventing concurrent enqueue/eviction from ever deleting newer points.
                        Iterator<QueuedPoint> it = mPendingQueue.iterator();
                        while (it.hasNext()) {
                            if (uploadedSeqIds.contains(it.next().seqId)) {
                                it.remove();
                            }
                        }
                        savePendingQueueLocked();
                    }
                    TelemetryStore.getInstance(mContext).incrementCounter("gps_upload_ok_total");
                    Log.i(TAG, "Uploaded " + batch.size() + " GPS point(s) to " + endpoint + " (HTTP " + code + ")");
                } else {
                    TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
                    telemetry.incrementCounter("gps_upload_fail_total");
                    telemetry.recordEvent(TelemetryStore.EVENT_SYS_HUB_FAIL, code, 0);
                    Log.w(TAG, "GPS upload HTTP " + code + " to " + endpoint + "; will retry later.");
                }
            } catch (Exception e) {
                TelemetryStore.getInstance(mContext).incrementCounter("gps_upload_fail_total");
                Log.w(TAG, "GPS upload failed (offline?): " + e.getMessage());
            } finally {
                HttpConnectionUtils.disconnectQuietly(conn);
            }
        }
    }

    @Nullable
    private HumlaCoreMetrics snapshotCoreMetrics() {
        try {
            MumlaService service = mService;
            if (service != null && service.isConnected()) {
                IHumlaSession session = service.HumlaSession();
                if (session != null) {
                    return session.getCoreMetricsSnapshot();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void ensureQueueLoadedSync() {
        if (mQueueLoaded) return;
        synchronized (mQueueLock) {
            if (mQueueLoaded) return;
            mPendingQueue.clear();
            String raw = mPrefs.getString(KEY_PENDING_QUEUE, null);
            if (raw != null && !raw.isEmpty()) {
                try {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject obj = arr.optJSONObject(i);
                        if (obj != null) {
                            mPendingQueue.add(new QueuedPoint(mNextSeqId++, obj));
                        }
                    }
                } catch (Exception ignored) {}
            }
            mQueueLoaded = true;
        }
    }

    private void savePendingQueueLocked() {
        JSONArray arr = new JSONArray();
        for (QueuedPoint qp : mPendingQueue) {
            arr.put(qp.payload);
        }
        mPrefs.edit().putString(KEY_PENDING_QUEUE, arr.toString()).apply();
    }
}
