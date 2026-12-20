package se.lublin.mumla.service;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.mumla.Settings;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.util.HttpConnectionUtils;

/**
 * Timezone Guardian for dedicated walkie-talkie devices.
 * Prevents system clock from drifting or resetting to GMT+0 when running over Wi-Fi without SIM/NITZ.
 *
 * Security & Reliability:
 * - {@link #ACTION_SYNC_TIMEZONE} is registered {@code RECEIVER_NOT_EXPORTED} with package-scoped PendingIntent.
 * - Prefers HTTPS endpoints (avoiding Android 9+ cleartext traffic failures), with Android 8.1 fallback.
 * - Guards {@code setprop} with a 3-second timeout so a hung subprocess cannot stall background workers.
 * - Uses single AlarmManager hourly schedule + short WakeLock during sync.
 * - The IP lookup (network) runs only at start, after a network change or a settings change, once a
 *   day, or 6 h after a lookup with no answer ({@link IpTimezoneCache}); the hourly run re-applies the
 *   remembered answer without waking the modem.
 */
public class TimezoneGuardianManager {
    private static final String TAG = "TimezoneGuardian";
    public static final String ACTION_SYNC_TIMEZONE = "se.lublin.mumla.action.TIMEZONE_SYNC";
    private static final long SETPROP_TIMEOUT_MS = 3_000L;
    private static final long SYNC_WAKELOCK_TIMEOUT_MS = 15_000L;

    private static volatile TimezoneGuardianManager sInstance;

    private final Context mContext;
    private final Settings mSettings;
    private final Handler mMainHandler;
    private final AtomicBoolean mIsSyncing = new AtomicBoolean(false);
    private final Set<String> mValidTimezones = new HashSet<>();

    private ConnectivityManager.NetworkCallback mNetworkCallback;
    private BroadcastReceiver mSyncBroadcastReceiver;
    private boolean mStarted = false;
    private volatile long mLastSyncTimestamp = 0;
    private final IpTimezoneCache mIpCache = new IpTimezoneCache();
    /** The network the last availability callback named; registering reports the current one at once. */
    private Network mLastNetwork;
    private final Runnable mSyncRunnable = () -> syncNow(true);

    public static TimezoneGuardianManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (TimezoneGuardianManager.class) {
                if (sInstance == null) {
                    sInstance = new TimezoneGuardianManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private TimezoneGuardianManager(Context context) {
        mContext = context;
        mSettings = Settings.getInstance(context);
        mMainHandler = AppExecutors.mainHandler();
        mValidTimezones.addAll(Arrays.asList(TimeZone.getAvailableIDs()));
    }

    public synchronized void start() {
        if (mStarted) {
            return;
        }
        mStarted = true;
        Log.i(TAG, "Starting TimezoneGuardianManager...");

        // 1. Register internal-only broadcast receiver for hourly AlarmManager wakeup
        mSyncBroadcastReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && ACTION_SYNC_TIMEZONE.equals(intent.getAction())) {
                    boolean force = false;
                    if (intent.hasExtra("auto_timezone")) {
                        boolean auto = intent.getBooleanExtra("auto_timezone", true);
                        mSettings.setAutoTimezoneEnabled(auto);
                        force = true;
                        Log.i(TAG, "Updated auto_timezone setting via broadcast: " + auto);
                    }
                    if (intent.hasExtra("manual_timezone")) {
                        String manual = intent.getStringExtra("manual_timezone");
                        if (manual != null && isValidTimezone(manual)) {
                            mSettings.setManualTimezone(manual);
                            force = true;
                            Log.i(TAG, "Updated manual_timezone setting via broadcast: " + manual);
                        }
                    }
                    if (force) {
                        mIpCache.onNetworkChanged(); // a settings change asks the network again
                    }
                    Log.i(TAG, "Received sync broadcast, triggering sync (force=" + force + ")");
                    syncNow(force);
                }
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_SYNC_TIMEZONE);
        ContextCompat.registerReceiver(mContext, mSyncBroadcastReceiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);

        // 2. Schedule single recurring AlarmManager (every 1 hour) for deep sleep survival
        scheduleHourlyAlarm();

        // 3. Register NetworkCallback for connectivity state changes (e.g. Wi-Fi connected)
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        Log.i(TAG, "Network became available, scheduling timezone sync...");
                        if (mLastNetwork != null && !mLastNetwork.equals(network)) {
                            mIpCache.onNetworkChanged(); // a different network: maybe another country
                        }
                        mLastNetwork = network;
                        triggerSyncDelayed(3000);
                    }
                };
                cm.registerNetworkCallback(request, mNetworkCallback);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to register NetworkCallback", e);
        }

        // 4. Initial sync
        triggerSyncDelayed(1500);
    }

    public synchronized void stop() {
        if (!mStarted) {
            return;
        }
        mStarted = false;
        Log.i(TAG, "Stopping TimezoneGuardianManager...");

        mMainHandler.removeCallbacks(mSyncRunnable);

        if (mSyncBroadcastReceiver != null) {
            try {
                mContext.unregisterReceiver(mSyncBroadcastReceiver);
            } catch (Exception ignored) {}
            mSyncBroadcastReceiver = null;
        }

        if (mNetworkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(mNetworkCallback);
                }
            } catch (Exception ignored) {}
            mNetworkCallback = null;
        }

        cancelHourlyAlarm();
    }

    public void triggerSyncDelayed(long delayMs) {
        mMainHandler.removeCallbacks(mSyncRunnable);
        mMainHandler.postDelayed(mSyncRunnable, delayMs);
    }

    public void syncNow() {
        syncNow(true);
    }

    /**
     * Synchronous entry point intended for background callers such as {@link BootReceiver} {@code goAsync()}.
     */
    public void syncNowBlocking() {
        performSync(true);
    }

    private void syncNow(boolean force) {
        AppExecutors.io().execute(() -> performSync(force));
    }

    private void performSync(boolean force) {
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!force && mLastSyncTimestamp > 0 && (nowElapsed - mLastSyncTimestamp < 50 * 60 * 1000L)) {
            Log.d(TAG, "Skipping redundant periodic timezone sync (synced recently).");
            return;
        }

        if (!mIsSyncing.compareAndSet(false, true)) {
            Log.d(TAG, "Sync already in progress, skipping.");
            return;
        }

        PowerManager.WakeLock wakeLock = null;
        try {
            try {
                PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:TimezoneSync");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(SYNC_WAKELOCK_TIMEOUT_MS);
                }
            } catch (Exception ignored) {}

            boolean autoEnabled = mSettings.isAutoTimezoneEnabled();
            String manualTz = mSettings.getManualTimezone();
            Log.i(TAG, "performSync: autoEnabled=" + autoEnabled + ", manualTz=" + manualTz);

            String targetTz;
            if (autoEnabled) {
                long now = SystemClock.elapsedRealtime();
                if (isNetworkConnected() && mIpCache.needsLookup(now)) {
                    String ipTz = fetchTimezoneFromIp();
                    boolean valid = ipTz != null && isValidTimezone(ipTz);
                    mIpCache.onLookup(now, valid ? ipTz : null);
                    if (valid) {
                        Log.i(TAG, "Resolved IP timezone: " + ipTz);
                    } else {
                        Log.w(TAG, "Failed to resolve valid IP timezone");
                    }
                }
                String cached = mIpCache.timezone();
                if (cached != null) {
                    targetTz = cached;
                } else {
                    Log.i(TAG, "No IP timezone known yet, enforcing fallback manual timezone: " + manualTz);
                    targetTz = manualTz;
                }
            } else {
                Log.i(TAG, "Auto timezone is disabled by user, enforcing manual timezone: " + manualTz);
                targetTz = manualTz;
            }

            if (targetTz != null && isValidTimezone(targetTz)) {
                applySystemTimezone(targetTz);
                mLastSyncTimestamp = SystemClock.elapsedRealtime();
            } else {
                Log.e(TAG, "Invalid target timezone: " + targetTz);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error during timezone sync", e);
        } finally {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) {
                        wakeLock.release();
                    }
                } catch (Exception ignored) {}
            }
            mIsSyncing.set(false);
        }
    }

    /**
     * Queries IP timezone preferring HTTPS endpoints (compatible with Android 9+ cleartext policy)
     * with an Android 8.1-compatible fallback when HTTPS endpoints are unreachable.
     */
    private String fetchTimezoneFromIp() {
        // Attempt 1: HTTPS ipwho.is (worldtimeapi.org aborts the TLS handshake on the radios' Android 8.1,
        // on Wi-Fi and 4G alike, so it goes second instead of costing every lookup a failed handshake)
        String tz = queryHttpTimezone("https://ipwho.is/?fields=success,timezone", json -> {
            if (json.optBoolean("success", false)) {
                JSONObject tzObj = json.optJSONObject("timezone");
                if (tzObj != null) {
                    return tzObj.optString("id", null);
                }
                return json.optString("timezone", null);
            }
            return null;
        });
        if (tz != null && !tz.isEmpty()) {
            return tz;
        }

        // Attempt 2: HTTPS worldtimeapi.org
        tz = queryHttpTimezone("https://worldtimeapi.org/api/ip",
                json -> json.optString("timezone", null));
        if (tz != null && !tz.isEmpty()) {
            return tz;
        }

        // Attempt 3: Cleartext fallback ONLY on Android 8.1 (API < 28) devices where HTTPS root CAs may be older
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            tz = queryHttpTimezone("http://ip-api.com/json/?fields=status,timezone", json -> {
                if ("success".equalsIgnoreCase(json.optString("status"))) {
                    return json.optString("timezone", null);
                }
                return null;
            });
        }
        return tz;
    }

    private interface JsonParser<T> {
        T parse(JSONObject json) throws Exception;
    }

    private String queryHttpTimezone(String endpoint, JsonParser<String> parser) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "Mumla-WalkieTalkie/1.0");
            conn.setRequestProperty("Accept", "application/json");

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                    JSONObject json = new JSONObject(sb.toString());
                    return parser.parse(json);
                }
            } else {
                HttpConnectionUtils.drainResponseQuietly(conn, code);
                Log.w(TAG, "HTTP query failed for " + endpoint + " with code " + code);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query timezone from " + endpoint + ": " + e.getMessage());
        } finally {
            HttpConnectionUtils.disconnectQuietly(conn);
        }
        return null;
    }

    public void applySystemTimezone(String tzId) {
        String currentProp = getSystemProperty("persist.sys.timezone", "");
        String currentDefault = TimeZone.getDefault().getID();
        if (tzId.equals(currentDefault) && tzId.equals(currentProp)) {
            Log.d(TAG, "Timezone already matches " + tzId + ", skipping redundant system apply.");
            return;
        }
        Log.i(TAG, "applySystemTimezone: target=" + tzId + ", currentDefault=" + currentDefault + ", persist.sys.timezone=" + currentProp);

        // 1. AlarmManager.setTimeZone
        try {
            AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.setTimeZone(tzId);
                Log.i(TAG, "AlarmManager.setTimeZone(" + tzId + ") succeeded");
            }
        } catch (SecurityException se) {
            Log.w(TAG, "AlarmManager.setTimeZone requires SET_TIME_ZONE system permission: " + se.getMessage());
        } catch (Exception e) {
            Log.w(TAG, "AlarmManager.setTimeZone failed: " + e.getMessage());
        }

        // 2. Set persist.sys.timezone via SystemProperties reflection
        boolean propSet = false;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method setMethod = sp.getMethod("set", String.class, String.class);
            setMethod.invoke(null, "persist.sys.timezone", tzId);
            propSet = true;
            Log.i(TAG, "Set persist.sys.timezone via SystemProperties.set succeeded: " + tzId);
        } catch (Exception e) {
            Log.w(TAG, "SystemProperties.set failed: " + e.getMessage());
        }

        // 3. Fallback to process exec "setprop persist.sys.timezone" with 3s timeout
        if (!propSet || !tzId.equals(getSystemProperty("persist.sys.timezone", ""))) {
            execSetpropWithTimeout(tzId);
        }

        // 4. Update JVM default timezone
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(tzId));
        } catch (Exception ignored) {}

        Log.i(TAG, "Timezone Guardian: Applied " + tzId + ". Local time is now: " + new Date());
    }

    private void execSetpropWithTimeout(String tzId) {
        Process p = null;
        try {
            p = new ProcessBuilder("setprop", "persist.sys.timezone", tzId)
                    .redirectErrorStream(true)
                    .start();
            boolean finished;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                finished = p.waitFor(SETPROP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } else {
                long deadline = SystemClock.elapsedRealtime() + SETPROP_TIMEOUT_MS;
                finished = false;
                while (SystemClock.elapsedRealtime() < deadline) {
                    try {
                        p.exitValue();
                        finished = true;
                        break;
                    } catch (IllegalThreadStateException stillRunning) {
                        Thread.sleep(50L);
                    }
                }
            }
            if (!finished) {
                Log.w(TAG, "setprop timed out after " + SETPROP_TIMEOUT_MS + "ms; destroying process.");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    p.destroyForcibly();
                } else {
                    p.destroy();
                }
            } else {
                Log.i(TAG, "Executed setprop persist.sys.timezone " + tzId);
            }
        } catch (Exception e) {
            Log.e(TAG, "Process exec setprop failed", e);
        } finally {
            if (p != null) {
                try { p.getInputStream().close(); } catch (Exception ignored) {}
                try { p.getOutputStream().close(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean isValidTimezone(String tzId) {
        if (tzId == null || tzId.trim().isEmpty()) {
            return false;
        }
        return mValidTimezones.contains(tzId);
    }

    private boolean isNetworkConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Network network = cm.getActiveNetwork();
                    if (network != null) {
                        NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
                        return capabilities != null &&
                                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    }
                } else {
                    NetworkInfo info = cm.getActiveNetworkInfo();
                    return info != null && info.isConnected();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to check network connectivity", e);
        }
        return false;
    }

    private String getSystemProperty(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method getMethod = sp.getMethod("get", String.class, String.class);
            return (String) getMethod.invoke(null, key, def);
        } catch (Exception ignored) {}
        return def;
    }

    private void scheduleHourlyAlarm() {
        try {
            AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                Intent intent = new Intent(ACTION_SYNC_TIMEZONE);
                intent.setPackage(mContext.getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(
                        mContext,
                        1001,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
                );

                long triggerAtMillis = SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_HOUR;
                am.setInexactRepeating(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtMillis,
                        AlarmManager.INTERVAL_HOUR,
                        pi
                );
                Log.i(TAG, "Scheduled hourly AlarmManager timezone sync.");
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to schedule AlarmManager sync", e);
        }
    }

    private void cancelHourlyAlarm() {
        try {
            AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                Intent intent = new Intent(ACTION_SYNC_TIMEZONE);
                intent.setPackage(mContext.getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(
                        mContext,
                        1001,
                        intent,
                        PendingIntent.FLAG_NO_CREATE | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
                );
                if (pi != null) {
                    am.cancel(pi);
                    pi.cancel();
                }
            }
        } catch (Exception ignored) {}
    }
}
