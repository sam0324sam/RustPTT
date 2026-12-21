package se.lublin.mumla.service;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.IUser;
import se.lublin.humla.net.HumlaConnection;
import se.lublin.humla.net.RustpttPingPayloadProvider;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.Settings;
import se.lublin.mumla.location.FixConverger;
import se.lublin.mumla.location.FixQueue;
import se.lublin.mumla.location.HealthSnapshot;
import se.lublin.mumla.location.LeadTimeEstimator;
import se.lublin.mumla.location.SamplingPolicy;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.location.LocationPermissions;
import se.lublin.humla.ConnectionState;
import se.lublin.mumla.telemetry.TelemetryCodes;

/**
 * Low-power GPS sampler for ski walkie-talkies. Fixes ride the Mumble TCP heartbeat:
 * 1. {@link HumlaConnection} reports when the next heartbeat is due. An exact allow-while-idle alarm
 *    switches GPS on {@link LeadTimeEstimator#leadSeconds()} earlier so the fix can ride that heartbeat.
 * 2. {@link SamplingPolicy} (60 s minimum, plus the Wi-Fi / no-sky / failure / battery / stationary
 *    intervals of {@link #computeNextBeaconIntervalMs()}) decides whether a heartbeat gets a sample.
 * 3. GPS fixes are refined by {@link FixConverger} and stored in {@link FixQueue}, which every heartbeat
 *    drains until the server acks them. The heartbeat never waits for GPS.
 * 4. PTT sends a heartbeat early when fixes are queued; the server's REPORT_NOW samples immediately
 *    (ignoring intervals and backoff) and sends a heartbeat once the fix is done or timed out.
 * 5. While logged in but not connected, the same alarm ticks at the last heartbeat interval (300 s if
 *    none was learned) and samples GPS only, so the track is queued and sent after reconnecting.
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
    /** Two indoor (no-sky) failures in a row are enough: a third and fourth try almost never see sky either. */
    static final int INDOOR_NO_SKY_DEEP_THRESHOLD = 2;
    /** Weakest peak C/N0 (dB-Hz) that counts as "some sky visible"; fainter glints cannot be tracked. */
    static final float NO_SKY_MIN_USABLE_CN0 = 20.0f;
    public static final long XTRA_INJECTION_INTERVAL_MS = 6 * 3600 * 1000L;
    public static final long EPHEMERIS_STALE_MS = 2 * 3600 * 1000L;
    public static final long WIFI_LOST_RETRY_DELAY_MS = 10 * 1000L;
    /** Talking indoors resets a GPS backoff at most this often (it used to be 2 min: a try every ~10 min). */
    public static final long PTT_WAKE_COOLDOWN_MS = 15 * 60 * 1000L;
    /** A new serving cell (probably moving, e.g. leaving a lodge) ends a GPS backoff at most this often. */
    public static final long CELL_WAKE_COOLDOWN_MS = 5 * 60 * 1000L;
    /** A PTT sends an early heartbeat (when fixes are queued) at most this often. */
    public static final long PTT_PING_MIN_INTERVAL_MS = 60 * 1000L;
    /** After a heartbeat or PTT the modem stays awake this long, so XTRA downloads cost no extra radio wake-up. */
    static final long MODEM_AWAKE_WINDOW_MS = 10 * 1000L;
    /** Overall fix timeout, also when the fix is aligned to a heartbeat. */
    public static final long GPS_FIX_TIMEOUT_MS = 45 * 1000L;
    public static final long GPS_COLD_FIX_TIMEOUT_MS = 90 * 1000L;
    public static final long GPS_OUTDOOR_EXTEND_MS = 90 * 1000L;
    // Indoor early abort: if no satellite reached a usable C/N0 this far into a fix, the remaining
    // 20-65s of the 45s/90s window almost never yields a GPS fix, so stop GNSS (and its wakelock) now.
    public static final long GPS_NO_SKY_EARLY_ABORT_MS = 25 * 1000L;
    private static final int OUTDOOR_SKY_MIN_SATS = 4;
    private static final float OUTDOOR_SKY_MIN_CN0 = 25.0f;
    private static final float STATIONARY_DISTANCE_METERS = 30.0f;
    private static final String MASKED_BSSID = "02:00:00:00:00:00";

    /** Offline wake-up period when no heartbeat interval has been learned yet. */
    static final long OFFLINE_DEFAULT_INTERVAL_MS = 300 * 1000L;

    private static final String ACTION_ALIGNED_WAKE = "se.lublin.mumla.action.GPS_ALIGNED_WAKE";
    private static final int ALIGNED_WAKE_REQUEST_CODE = 1002;
    // What the single pending wake alarm is for. One PendingIntent serves both, so they never coexist.
    private static final int WAKE_NONE = 0;
    private static final int WAKE_ALIGNED = 1;
    private static final int WAKE_OFFLINE = 2;
    /** "No sample yet": far enough in the past that every interval has elapsed, without overflow. */
    static final long NEVER = Long.MIN_VALUE / 4;

    static final String SRC_GPS = "GPS";
    static final String SRC_GPS_COARSE = "GPS粗略";
    static final String SRC_NETWORK = "網路定位";
    static final String SRC_LAST_KNOWN = "最後已知";
    static final String SRC_CACHED = "快取定位";
    static final String SRC_WIFI_STATIONARY = "Wi-Fi靜止";

    private static volatile GpsBeaconManager sInstance;

    private final Context mContext;
    private final Handler mMainHandler;
    /** Single thread: builds the queue (reads SharedPreferences) and performs all of its disk writes. */
    private final ExecutorService mFixQueueIo;
    private volatile FixQueue mFixQueue;
    private final SamplingPolicy mSamplingPolicy = new SamplingPolicy();
    private LeadTimeEstimator mLeadTime = new LeadTimeEstimator(false);

    private volatile MumlaService mService;
    private boolean mStarted = false;
    private BroadcastReceiver mAlignedWakeReceiver;
    private int mWakeMode = WAKE_NONE;

    // Heartbeat alignment. Written on the ping thread: mHeartbeatIntervalS, mLastModemActivityElapsedMs.
    private volatile int mHeartbeatIntervalS = 0;
    private volatile long mLastModemActivityElapsedMs = 0L;
    private long mNextHeartbeatElapsedMs = 0L;
    /** Heartbeat time (aligned samples) or start time (immediate samples) of the last sample. */
    private long mLastSampleAnchorMs = NEVER;
    private long mLastPttPingElapsedMs = 0L;
    private boolean mReportNowPending = false;

    private Location mLastAccurateLocation;
    private long mLastGpsFixElapsedMs = 0L;
    private int mConsecutiveColdFailures = 0;
    private int mConsecutiveNoSkyFailures = 0;
    private long mLastXtraInjectionMs = NEVER;
    private long mLastPttWakeElapsedMs = 0L;
    private long mLastCellWakeElapsedMs = 0L;
    private final ServingCellTracker mCellTracker = new ServingCellTracker();
    private boolean mCellQueryRunning = false;
    private boolean mOutdoorStationary = false;
    private boolean mWifiStationary = false;
    private long mLastWifiReportedFixTimeMs = 0L;
    private volatile boolean mHadWifi = false;

    private volatile int mLatestBatteryPercent = 100;
    private volatile boolean mLatestIsCharging = false;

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
    private ConnectivityManager.NetworkCallback mWifiNetworkCallback;

    private final Runnable mWifiLostRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mStarted || isWifiConnected()) return;
            mHadWifi = false;
            Log.i(TAG, "Wi-Fi lost for 10s (likely moved outdoors); resetting backoff and sampling GPS.");
            mConsecutiveColdFailures = 0;
            mConsecutiveNoSkyFailures = 0;
            mWifiStationary = false;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = NEVER;
            }
            sampleNowIfAllowed("Wi-Fi lost");
        }
    };

    private final RustpttPingPayloadProvider mPayloadProvider = new RustpttPingPayloadProvider() {
        @Override
        public List<Mumble.RustpttFix> pendingFixes(int max) {
            FixQueue q = mFixQueue;
            return q != null ? q.pendingFixes(max) : Collections.emptyList();
        }

        @Override
        public Mumble.RustpttHealth health() {
            FixQueue q = mFixQueue;
            return q != null ? q.health() : buildHealth();
        }

        @Override
        public void onFixAck(long ackSeq) {
            FixQueue q = mFixQueue;
            if (q != null) {
                q.onFixAck(ackSeq);
            }
        }
    };

    private final HumlaConnection.HeartbeatListener mHeartbeatListener = this::onNextHeartbeat;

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
        mMainHandler = AppExecutors.mainHandler();
        mFixQueueIo = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MumlaFixQueue");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        mFixQueueIo.execute(() -> {
            FixQueue queue = new FixQueue(new FixQueue.PrefsStore(
                    mContext.getSharedPreferences(FixQueue.PREFS_NAME, Context.MODE_PRIVATE)), mFixQueueIo);
            queue.setHealthSupplier(this::buildHealth);
            mFixQueue = queue;
            Log.i(TAG, "Fix queue loaded (queued=" + queue.size() + ")");
        });
    }

    /** Payload (queued fixes + health) for every TCP heartbeat; set on each new connection. */
    public RustpttPingPayloadProvider payloadProvider() {
        return mPayloadProvider;
    }

    /** Heartbeat timing listener; set on each new connection. */
    public HumlaConnection.HeartbeatListener heartbeatListener() {
        return mHeartbeatListener;
    }

    public synchronized void start(MumlaService service) {
        mService = service;
        if (mStarted) {
            return;
        }
        mStarted = true;
        mHadWifi = isWifiConnected();
        mLeadTime = new LeadTimeEstimator(DeviceRole.current(mContext) == DeviceRole.RADIO && !mHadWifi);
        registerNetworkCallbacks();
        registerAlignedWakeReceiver();
        Log.i(TAG, "GpsBeaconManager started (heartbeat-aligned, lead=" + mLeadTime.leadSeconds()
                + "s, wifi=" + mHadWifi + ")");
    }

    public synchronized void stop() {
        if (!mStarted) return;
        mStarted = false;
        unregisterNetworkCallbacks();
        cancelWake();
        unregisterAlignedWakeReceiver();
        mMainHandler.removeCallbacks(mWifiLostRunnable);
        cancelActiveFix();
        mReportNowPending = false;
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
                        if (cancelFixOnWifiConnected(mFixInProgress, mReportNowPending)) {
                            Log.i(TAG, "Wi-Fi connected; cancelling active GPS fix.");
                            cancelActiveFix();
                        }
                        maybeInjectXtra();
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
    }

    // ---------------------------------------------------------------------------------------------
    // Heartbeat alignment
    // ---------------------------------------------------------------------------------------------

    /** Ping thread: the next TCP heartbeat is expected at {@code heartbeatElapsedMs}. */
    private void onNextHeartbeat(long heartbeatElapsedMs, int intervalS) {
        mHeartbeatIntervalS = intervalS;
        // Called as a heartbeat goes out (and at session start), so the modem is awake right now.
        mLastModemActivityElapsedMs = SystemClock.elapsedRealtime();
        mMainHandler.post(() -> planAlignedSample(heartbeatElapsedMs));
    }

    private void planAlignedSample(long heartbeatElapsedMs) {
        if (!mStarted) return;
        // Always remember the heartbeat: the ServerSync notice reaches the main looper before
        // onConnected flips the state to CONNECTED, and the connected transition plans it from here.
        mNextHeartbeatElapsedMs = heartbeatElapsedMs;
        // Still CONNECTING (see above), or a notice posted just before the connection dropped: the
        // offline ticks own the alarm until the state change runs.
        if (isOffline()) return;
        maybeInjectXtra();
        maybeCheckServingCell();
        if (!isAlignedSampleDue(heartbeatElapsedMs)) {
            // Conditions are re-checked at the next heartbeat; no wake-up for a heartbeat we would skip.
            cancelWake();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        armWake(WAKE_ALIGNED, now + nextAlarmDelayMs(true, now, heartbeatElapsedMs, mLeadTime.leadSeconds(),
                mHeartbeatIntervalS));
    }

    /** Main thread, from the alarm broadcast (which holds a wakelock until this returns). */
    private void onWakeAlarm() {
        int mode = mWakeMode;
        mWakeMode = WAKE_NONE;
        if (!mStarted) return;
        if (isOffline()) {
            onOfflineTick();
            return;
        }
        if (mode == WAKE_OFFLINE || mFixInProgress) return;
        long heartbeatElapsedMs = mNextHeartbeatElapsedMs;
        if (!isAlignedSampleDue(heartbeatElapsedMs)) return;
        startSample(heartbeatElapsedMs, "heartbeat in "
                + Math.max(0L, heartbeatElapsedMs - SystemClock.elapsedRealtime()) / 1000L + "s", false);
    }

    /**
     * Logged in but not connected (connecting / auto-reconnecting): keep sampling so the track is not lost;
     * the queue (200 points) is sent once the connection is back. GPS only: no network location, no XTRA
     * unless on Wi-Fi, never a reconnect, so this never wakes 4G by itself.
     */
    private void onOfflineTick() {
        long now = SystemClock.elapsedRealtime();
        if (!mFixInProgress && mSamplingPolicy.shouldSample(now, mLastSampleAnchorMs, nextAllowedMs(), false)) {
            startSample(now, "offline", true);
        }
        armWake(WAKE_OFFLINE, now + nextAlarmDelayMs(false, now, 0L, 0, mHeartbeatIntervalS));
    }

    /**
     * Main thread: the connection state changed. While offline, start the offline ticks (once: repeated
     * reconnect attempts must not keep pushing the alarm out). Connected: the heartbeat notifications take
     * over the alarm. Logged out: no alarm.
     */
    public void onConnectionStateChanged() {
        mMainHandler.post(() -> {
            if (!mStarted) return;
            if (isOffline()) {
                if (mWakeMode != WAKE_OFFLINE) {
                    long now = SystemClock.elapsedRealtime();
                    long delayMs = nextAlarmDelayMs(false, now, 0L, 0, mHeartbeatIntervalS);
                    Log.i(TAG, "Not connected; GPS-only offline sampling every " + (delayMs / 1000L) + "s.");
                    armWake(WAKE_OFFLINE, now + delayMs);
                }
            } else if (shouldPlanAlignedOnConnect(isConnected(), mNextHeartbeatElapsedMs,
                    SystemClock.elapsedRealtime())) {
                // Replaces any offline wake (one PendingIntent). Whichever of this and the heartbeat
                // notice runs first, the later one plans with the same heartbeat time.
                planAlignedSample(mNextHeartbeatElapsedMs);
            } else if (mWakeMode == WAKE_OFFLINE || !isConnected()) {
                cancelWake();
            }
        });
    }

    /** On a connected transition, plan the aligned sample for a heartbeat notice that is still ahead. */
    static boolean shouldPlanAlignedOnConnect(boolean connected, long nextHeartbeatElapsedMs, long nowMs) {
        return connected && nextHeartbeatElapsedMs > nowMs;
    }

    private boolean isOffline() {
        MumlaService service = mService;
        return service != null && wantsOfflineSampling(service.getConnectionState(), service.isReconnecting());
    }

    private boolean isConnected() {
        MumlaService service = mService;
        return service != null && service.isConnected();
    }

    /** Offline sampling runs while the service wants a connection but has none. */
    static boolean wantsOfflineSampling(ConnectionState state, boolean reconnecting) {
        return state == ConnectionState.CONNECTING
                || (state == ConnectionState.CONNECTION_LOST && reconnecting);
    }

    /**
     * Delay until the next wake alarm. Connected: GPS on {@code leadSeconds} before the heartbeat due at
     * {@code heartbeatElapsedMs} (now if that is already past). Disconnected: the last learned heartbeat
     * interval, or {@link #OFFLINE_DEFAULT_INTERVAL_MS} when none was learned.
     */
    static long nextAlarmDelayMs(boolean connected, long nowMs, long heartbeatElapsedMs, int leadSeconds,
                                 int learnedIntervalS) {
        if (connected) {
            return alignedWakeAtMs(heartbeatElapsedMs, leadSeconds, nowMs) - nowMs;
        }
        return learnedIntervalS > 0 ? learnedIntervalS * 1000L : OFFLINE_DEFAULT_INTERVAL_MS;
    }

    private boolean isAlignedSampleDue(long heartbeatElapsedMs) {
        return mSamplingPolicy.shouldSample(heartbeatElapsedMs, mLastSampleAnchorMs, nextAllowedMs(), false);
    }

    private long nextAllowedMs() {
        return mLastSampleAnchorMs + computeNextBeaconIntervalMs();
    }

    /** When GPS must be switched on for a heartbeat due at {@code heartbeatElapsedMs}; never in the past. */
    static long alignedWakeAtMs(long heartbeatElapsedMs, int leadSeconds, long nowElapsedMs) {
        return Math.max(nowElapsedMs, heartbeatElapsedMs - leadSeconds * 1000L);
    }

    private PendingIntent alignedWakeIntent(int flags) {
        Intent intent = new Intent(ACTION_ALIGNED_WAKE);
        intent.setPackage(mContext.getPackageName());
        return PendingIntent.getBroadcast(mContext, ALIGNED_WAKE_REQUEST_CODE, intent,
                flags | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * ELAPSED_REALTIME_WAKEUP + allow-while-idle: fires (and wakes the CPU) in deep sleep and in Doze,
     * unlike the heartbeat's own executor, whose clock stops while the CPU sleeps.
     */
    private void armWake(int mode, long atElapsedMs) {
        mWakeMode = mode;
        AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = alignedWakeIntent(PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pi);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Exact alarm refused; using an inexact wake-up: " + e.getMessage());
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pi);
        }
    }

    private void cancelWake() {
        mWakeMode = WAKE_NONE;
        AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = alignedWakeIntent(PendingIntent.FLAG_NO_CREATE);
        if (am != null && pi != null) {
            am.cancel(pi);
        }
    }

    private void registerAlignedWakeReceiver() {
        mAlignedWakeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && ACTION_ALIGNED_WAKE.equals(intent.getAction())) {
                    onWakeAlarm();
                }
            }
        };
        ContextCompat.registerReceiver(mContext, mAlignedWakeReceiver, new IntentFilter(ACTION_ALIGNED_WAKE),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private void unregisterAlignedWakeReceiver() {
        if (mAlignedWakeReceiver != null) {
            try {
                mContext.unregisterReceiver(mAlignedWakeReceiver);
            } catch (Exception ignored) {}
            mAlignedWakeReceiver = null;
        }
    }

    /** @param gpsOnly offline: no network location provider, so the sample never uses mobile data */
    private void startSample(long anchorMs, String reason, boolean gpsOnly) {
        mLastSampleAnchorMs = anchorMs;
        performLocationSample(reason, gpsOnly);
    }

    /** Immediate sample that still honours the 60 s minimum and the interval / backoff rules. */
    private void sampleNowIfAllowed(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (mFixInProgress || !mSamplingPolicy.shouldSample(now, mLastSampleAnchorMs, nextAllowedMs(), false)) {
            return;
        }
        startSample(now, reason, isOffline());
    }

    private void sendHeartbeatNow() {
        MumlaService service = mService;
        if (service != null) {
            service.getRustpttLink().requestHeartbeatNow();
        }
    }

    /** Ping thread: health snapshot for the heartbeat. Must never throw (it would stop the pings). */
    private Mumble.RustpttHealth buildHealth() {
        try {
            TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
            MumlaService service = mService;
            HumlaCoreMetrics metrics = service != null ? service.getCoreMetricsSnapshot() : null;
            return HealthSnapshot.build(mLatestBatteryPercent, mLatestIsCharging, telemetry.getUptimeSeconds(),
                            metrics, mHeartbeatIntervalS)
                    .toBuilder()
                    .setPttLatencyMs(clampToInt(telemetry.getLatencyAvgMs("ptt_keydown_to_tx_ms")))
                    .setReconnects(clampToInt(telemetry.getCounter("reconnect_attempt_total")))
                    .build();
        } catch (RuntimeException e) {
            Log.w(TAG, "Health snapshot failed: " + e.getMessage());
            return null;
        }
    }

    private static int clampToInt(long v) {
        return (int) Math.max(0L, Math.min(v, Integer.MAX_VALUE));
    }

    // ---------------------------------------------------------------------------------------------
    // External triggers
    // ---------------------------------------------------------------------------------------------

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

    public void updateBatteryStatus(int percent, boolean isCharging) {
        mLatestBatteryPercent = percent;
        mLatestIsCharging = isCharging;
    }

    public void triggerImmediateBeacon(String reasonTag) {
        if (!mStarted) return;
        Log.i(TAG, "Immediate GPS beacon requested: " + reasonTag);
        mMainHandler.post(() -> {
            if (!mStarted || mFixInProgress) return;
            startSample(SystemClock.elapsedRealtime(), reasonTag, isOffline());
        });
    }

    /**
     * Server REPORT_NOW: locate right away ignoring interval and backoff (with convergence), then send a
     * heartbeat as soon as the fix is done or has timed out.
     */
    public void reportNow() {
        mMainHandler.post(() -> {
            if (!mStarted) return;
            mReportNowPending = true;
            if (mFixInProgress) {
                Log.i(TAG, "REPORT_NOW during an active fix; heartbeat follows when it ends.");
                return;
            }
            Log.i(TAG, "REPORT_NOW: sampling immediately.");
            startSample(SystemClock.elapsedRealtime(), "REPORT_NOW", false);
            if (!mFixInProgress) {
                // No permission or providers off: the sample finished synchronously.
                finishReportNow();
            }
        });
    }

    private void finishReportNow() {
        if (!mReportNowPending) return;
        mReportNowPending = false;
        Log.i(TAG, "REPORT_NOW done; sending heartbeat now.");
        sendHeartbeatNow();
    }

    /**
     * PTT means the modem is awake: send queued fixes right away (at most once a minute). If GPS is in
     * indoor/cold-failure backoff on 4G, the user is actively operating the radio: reset the backoff and
     * attempt a GPS fix now (throttled by a 15-minute cooldown).
     */
    public void onPttActivity() {
        if (!mStarted) return;
        mMainHandler.post(() -> {
            if (!mStarted) return;
            long now = SystemClock.elapsedRealtime();
            if (isConnected()) {
                // A PTT only wakes the modem when there is a connection to talk on.
                mLastModemActivityElapsedMs = now;
            }
            FixQueue queue = mFixQueue;
            int queued = queue != null ? queue.size() : 0;
            if (shouldPingOnPtt(now, mLastPttPingElapsedMs, queued)) {
                mLastPttPingElapsedMs = now;
                Log.i(TAG, "PTT with " + queued + " queued fix(es); sending heartbeat now.");
                sendHeartbeatNow();
            }
            maybeInjectXtra();

            if (mFixInProgress || mConsecutiveColdFailures <= 0) return;
            if (isWifiConnected()) return;
            if (!backoffWakeAllowed(now, mLastPttWakeElapsedMs, PTT_WAKE_COOLDOWN_MS)) return;
            mLastPttWakeElapsedMs = now;
            Log.i(TAG, "PTT activity during GPS backoff (coldFailures=" + mConsecutiveColdFailures
                    + "); resetting backoff and starting GPS fix.");
            mConsecutiveColdFailures = 0;
            mConsecutiveNoSkyFailures = 0;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = NEVER;
            }
            sampleNowIfAllowed("PTT");
        });
    }

    /** A PTT or cell-change reset of the GPS backoff is allowed once {@code cooldownMs} has passed since the last. */
    static boolean backoffWakeAllowed(long nowMs, long lastWakeMs, long cooldownMs) {
        return lastWakeMs <= 0L || nowMs - lastWakeMs >= cooldownMs;
    }

    /**
     * Main thread, as a heartbeat goes out (modem awake). During a GPS backoff on cellular, look up the
     * serving cell off the main thread; a new cell ends the backoff (see {@link ServingCellTracker}).
     */
    private void maybeCheckServingCell() {
        if (mConsecutiveColdFailures <= 0 || mFixInProgress || mCellQueryRunning || isWifiConnected()) return;
        // TelephonyManager.getAllCellInfo() needs FINE; COARSE alone gets a SecurityException.
        if (!LocationPermissions.hasFine(mContext)) return;
        TelephonyManager tm = (TelephonyManager) mContext.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return;
        mCellQueryRunning = true;
        AppExecutors.io().execute(() -> {
            String cell = null;
            try {
                cell = ServingCellTracker.queryServingCell(tm);
            } finally {
                String result = cell;
                mMainHandler.post(() -> {
                    mCellQueryRunning = false;
                    onServingCell(result);
                });
            }
        });
    }

    /** Main thread: the serving cell looked up at a heartbeat during a GPS backoff. */
    private void onServingCell(String cell) {
        if (!mStarted || !mCellTracker.onServingCell(cell)) return;
        if (mFixInProgress || mConsecutiveColdFailures <= 0 || isWifiConnected()) return;
        long now = SystemClock.elapsedRealtime();
        if (!backoffWakeAllowed(now, mLastCellWakeElapsedMs, CELL_WAKE_COOLDOWN_MS)) return;
        mLastCellWakeElapsedMs = now;
        Log.i(TAG, "Serving cell changed (likely moving, coldFailures=" + mConsecutiveColdFailures
                + "); resetting backoff and starting GPS fix.");
        mConsecutiveColdFailures = 0;
        mConsecutiveNoSkyFailures = 0;
        if (isEphemerisStale()) {
            mLastXtraInjectionMs = NEVER;
        }
        sampleNowIfAllowed("cell change");
    }

    /** PTT heartbeat throttle: only with queued fixes, and at most once per {@link #PTT_PING_MIN_INTERVAL_MS}. */
    static boolean shouldPingOnPtt(long nowMs, long lastPttPingMs, int queued) {
        if (queued <= 0) return false;
        return lastPttPingMs <= 0L || nowMs - lastPttPingMs >= PTT_PING_MIN_INTERVAL_MS;
    }

    /** On Wi-Fi the GPS stays off (the last fix stands for the position) unless REPORT_NOW is pending. */
    static boolean skipGpsOnWifi(boolean wifiConnected, boolean reportNowPending) {
        return wifiConnected && !reportNowPending;
    }

    /** Wi-Fi coming up ends a running fix, except one that answers a REPORT_NOW. */
    static boolean cancelFixOnWifiConnected(boolean fixInProgress, boolean reportNowPending) {
        return fixInProgress && !reportNowPending;
    }

    /** XTRA / time injection must not wake 4G on its own: only on Wi-Fi or right after a heartbeat or PTT. */
    static boolean isModemLikelyAwake(boolean wifiConnected, long nowMs, long lastModemActivityMs) {
        return wifiConnected || (lastModemActivityMs > 0L && nowMs - lastModemActivityMs <= MODEM_AWAKE_WINDOW_MS);
    }

    /** Both arguments are {@code SystemClock.elapsedRealtime()} values, so wall-clock changes cannot skip or stall it. */
    static boolean isXtraInjectionDue(long nowElapsedMs, long lastInjectionElapsedMs) {
        return lastInjectionElapsedMs == NEVER
                || nowElapsedMs - lastInjectionElapsedMs >= XTRA_INJECTION_INTERVAL_MS;
    }

    @SuppressLint("MissingPermission")
    private void maybeInjectXtra() {
        long nowMs = SystemClock.elapsedRealtime();
        if (!isXtraInjectionDue(nowMs, mLastXtraInjectionMs)) return;
        if (!hasLocationPermission()) return;
        if (!isModemLikelyAwake(isWifiConnected(), nowMs, mLastModemActivityElapsedMs)) {
            return;
        }
        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return;
        } catch (Exception e) {
            return;
        }
        mLastXtraInjectionMs = nowMs;
        try {
            lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_time_injection", null);
            lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_xtra_injection", null);
            Log.i(TAG, "Triggered GPS XTRA & time injection.");
        } catch (Exception e) {
            Log.w(TAG, "XTRA/time injection failed: " + e.getMessage());
        }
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

    /** Minimum time from the last sample to the next one; the source of SamplingPolicy's nextAllowedMs. */
    private long computeNextBeaconIntervalMs() {
        if (BatteryPolicy.isCritical(mLatestBatteryPercent, mLatestIsCharging)) {
            return CRITICAL_BATTERY_INTERVAL_MS;
        }
        if (mWifiStationary) {
            return STATIONARY_WIFI_DEEP_INTERVAL_MS;
        }
        long backoff = failureBackoffMs(mConsecutiveColdFailures, mConsecutiveNoSkyFailures);
        if (backoff > 0L) {
            return backoff;
        }
        if (BatteryPolicy.isBeaconLow(mLatestBatteryPercent, mLatestIsCharging)) {
            return LOW_BATTERY_INTERVAL_MS;
        }
        if (mOutdoorStationary) {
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

    /** COARSE is enough for a network-provider fix; the GPS provider itself also needs FINE. */
    private boolean hasLocationPermission() {
        return LocationPermissions.hasAny(mContext);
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

    // ---------------------------------------------------------------------------------------------
    // Fix acquisition
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private void performLocationSample(String reason, boolean gpsOnly) {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission missing; skipping GPS sample.");
            return;
        }
        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);

        // Never wake hardware GPS while connected to Wi-Fi, except for REPORT_NOW (a fresh fix was asked for)
        boolean onWifi = isWifiConnected();
        if (skipGpsOnWifi(onWifi, mReportNowPending)) {
            mWifiStationary = true;
            if (mLastAccurateLocation != null) {
                enqueueWifiStationary(mLastAccurateLocation);
            } else {
                Log.i(TAG, "Wi-Fi connected; skipping GPS search.");
            }
            return;
        }
        mWifiStationary = onWifi;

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
                enqueueFix(last, SRC_CACHED);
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

        boolean staleEphemeris = isEphemerisStale();
        long timeoutMs = staleEphemeris ? GPS_COLD_FIX_TIMEOUT_MS : GPS_FIX_TIMEOUT_MS;

        Log.i(TAG, "Starting location fix (" + reason + ", gps=" + gpsEnabled + ", net=" + netEnabled
                + ", stale=" + staleEphemeris + ", timeout=" + (timeoutMs / 1000L) + "s, lead="
                + mLeadTime.leadSeconds() + "s, coldFailures=" + mConsecutiveColdFailures + ")");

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
            cancelActiveFix();
            finishReportNow();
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
            mConsecutiveColdFailures++;
            updateNoSkyFailureCount();
            onFixResolved(mActiveNetworkFix, SRC_NETWORK);
        } else {
            mConsecutiveColdFailures++;
            updateNoSkyFailureCount();
            Location fallback = getBestLastKnownLocation(lm);
            if (fallback != null) {
                onFixResolved(fallback, SRC_LAST_KNOWN);
            } else {
                Log.w(TAG, "GPS fix timed out with no fallback (coldFailures=" + mConsecutiveColdFailures
                        + ", noSkyFailures=" + mConsecutiveNoSkyFailures
                        + ", sats=" + mPeakUsedSats + "/" + mPeakVisibleSats
                        + ", sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                        + ", eph=" + mPeakEphSats + ")");
                TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
                telemetry.incrementCounter(TelemetryCodes.GPS_TIMEOUT_TOTAL);
                telemetry.recordEvent(TelemetryCodes.EVENT_SYS_GPS_TIMEOUT, mConsecutiveColdFailures, mPeakVisibleSats);
                boolean usedGps = mFixUsesGps;
                cancelActiveFix();
                if (usedGps) {
                    mLeadTime.onTimeout();
                }
                finishReportNow();
            }
        }
    }

    private static boolean isUsableGpsFix(Location loc) {
        return !loc.hasAccuracy() || loc.getAccuracy() <= FixConverger.USABLE_ACC_M;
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
        cancelActiveFix();

        if (usedGps) {
            if (SRC_GPS.equals(sourceTag)) {
                mLeadTime.onFixTook((int) ((fixDurationMs + 999L) / 1000L));
            } else {
                mLeadTime.onTimeout();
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
                + ", nextLead=" + mLeadTime.leadSeconds() + "s)");
        if (SRC_GPS.equals(sourceTag) || SRC_GPS_COARSE.equals(sourceTag)) {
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
        }
        enqueueFix(loc, sourceTag);
        finishReportNow();
    }

    @SuppressLint("MissingPermission")
    private void cancelActiveFix() {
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

    // ---------------------------------------------------------------------------------------------
    // Queue
    // ---------------------------------------------------------------------------------------------

    /** Protocol source of a fix: 0 = GPS, 1 = coarse GPS (or network), 2 = last known, 3 = Wi-Fi stationary. */
    static int sourceForTag(String sourceTag) {
        if (SRC_GPS.equals(sourceTag)) return 0;
        if (SRC_GPS_COARSE.equals(sourceTag) || SRC_NETWORK.equals(sourceTag)) return 1;
        if (SRC_WIFI_STATIONARY.equals(sourceTag)) return 3;
        return 2;
    }

    /** On Wi-Fi the last GPS fix stands for the position; queue it once, not every 30 minutes. */
    private void enqueueWifiStationary(Location loc) {
        if (loc.getTime() == mLastWifiReportedFixTimeMs) {
            Log.d(TAG, "Wi-Fi stationary: last GPS fix already queued.");
            return;
        }
        mLastWifiReportedFixTimeMs = loc.getTime();
        enqueueFix(loc, SRC_WIFI_STATIONARY);
    }

    private void enqueueFix(Location loc, String sourceTag) {
        final long timeMs = loc.getTime();
        final double lat = loc.getLatitude();
        final double lon = loc.getLongitude();
        final Float accM = loc.hasAccuracy() ? loc.getAccuracy() : null;
        final Double altM = loc.hasAltitude() ? loc.getAltitude() : null;
        final int source = sourceForTag(sourceTag);
        FixQueue queue = mFixQueue;
        if (queue != null) {
            addToQueue(queue, timeMs, lat, lon, accM, altM, source, sourceTag);
        } else {
            // Still loading: the single queue thread runs this right after the queue exists.
            mFixQueueIo.execute(() -> {
                FixQueue loaded = mFixQueue;
                if (loaded != null) {
                    addToQueue(loaded, timeMs, lat, lon, accM, altM, source, sourceTag);
                }
            });
        }
    }

    private static void addToQueue(FixQueue queue, long timeMs, double lat, double lon, Float accM, Double altM,
                                   int source, String sourceTag) {
        if (queue.add(timeMs, lat, lon, accM, altM, source)) {
            Log.i(TAG, "Queued " + sourceTag + " fix for the heartbeat (queued=" + queue.size() + ")");
        } else {
            Log.d(TAG, "Skipping duplicate " + sourceTag + " fix (same time & coords as the last one).");
        }
    }
}
