package se.lublin.mumla.service;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.NonNull;

import se.lublin.mumla.location.LocationPermissions;
import se.lublin.mumla.util.AppExecutors;

/**
 * Signs that the radio is moving or in use: Wi-Fi coming and going, a new serving cell, PTT. Each ends
 * a GPS backoff through {@link Callbacks#resetBackoffAndSample(String)}. Main thread unless noted.
 */
final class MotionHints {
    private static final String TAG = "GpsBeaconManager";

    static final long WIFI_LOST_RETRY_DELAY_MS = 10 * 1000L;
    /** Talking indoors resets a GPS backoff at most this often (it used to be 2 min: a try every ~10 min). */
    static final long PTT_WAKE_COOLDOWN_MS = 15 * 60 * 1000L;
    /** A new serving cell (probably moving, e.g. leaving a lodge) ends a GPS backoff at most this often. */
    static final long CELL_WAKE_COOLDOWN_MS = 5 * 60 * 1000L;
    /** A PTT sends an early heartbeat (when fixes are queued) at most this often. */
    static final long PTT_PING_MIN_INTERVAL_MS = 60 * 1000L;
    private static final String MASKED_BSSID = "02:00:00:00:00:00";

    /** What the hints need from the beacon. */
    interface Callbacks {
        boolean isConnected();

        boolean isFixInProgress();

        /** Ends a running fix (Wi-Fi came up). */
        void cancelFix();

        void maybeInjectXtra();

        int queuedFixCount();

        void requestHeartbeatNow();

        /** Ends the failure backoff and samples now if the 60 s minimum and the intervals allow it. */
        void resetBackoffAndSample(String reason);
    }

    private final Context mContext;
    private final Handler mMainHandler;
    private final BeaconState mState;
    private final Callbacks mCallbacks;
    private final ServingCellTracker mCellTracker = new ServingCellTracker();
    private ConnectivityManager.NetworkCallback mWifiNetworkCallback;
    private boolean mCellQueryRunning = false;
    private long mLastPttPingElapsedMs = 0L;
    private long mLastPttWakeElapsedMs = 0L;
    private long mLastCellWakeElapsedMs = 0L;

    private final Runnable mWifiLostRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mState.started || isWifiConnected()) return;
            mState.hadWifi = false;
            Log.i(TAG, "Wi-Fi lost for 10s (likely moved outdoors); resetting backoff and sampling GPS.");
            mState.wifiStationary = false;
            mCallbacks.resetBackoffAndSample("Wi-Fi lost");
        }
    };

    MotionHints(@NonNull Context context, @NonNull Handler mainHandler, @NonNull BeaconState state,
                @NonNull Callbacks callbacks) {
        mContext = context;
        mMainHandler = mainHandler;
        mState = state;
        mCallbacks = callbacks;
    }

    // ---------------------------------------------------------------------------------------------
    // Pure decisions
    // ---------------------------------------------------------------------------------------------

    /** A PTT or cell-change reset of the GPS backoff is allowed once {@code cooldownMs} has passed since the last. */
    static boolean backoffWakeAllowed(long nowMs, long lastWakeMs, long cooldownMs) {
        return lastWakeMs <= 0L || nowMs - lastWakeMs >= cooldownMs;
    }

    /** PTT heartbeat throttle: only with queued fixes, and at most once per {@link #PTT_PING_MIN_INTERVAL_MS}. */
    static boolean shouldPingOnPtt(long nowMs, long lastPttPingMs, int queued) {
        if (queued <= 0) return false;
        return lastPttPingMs <= 0L || nowMs - lastPttPingMs >= PTT_PING_MIN_INTERVAL_MS;
    }

    /** Wi-Fi coming up ends a running fix, except one that answers a REPORT_NOW. */
    static boolean cancelFixOnWifiConnected(boolean fixInProgress, boolean reportNowPending) {
        return fixInProgress && !reportNowPending;
    }

    // ---------------------------------------------------------------------------------------------
    // Wi-Fi
    // ---------------------------------------------------------------------------------------------

    void registerNetworkCallbacks() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            NetworkRequest wifiReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            mWifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    mState.hadWifi = true;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.post(() -> {
                        if (!mState.started) return;
                        mState.wifiStationary = true;
                        if (cancelFixOnWifiConnected(mCallbacks.isFixInProgress(), mState.reportNowPending)) {
                            Log.i(TAG, "Wi-Fi connected; cancelling active GPS fix.");
                            mCallbacks.cancelFix();
                        }
                        mCallbacks.maybeInjectXtra();
                    });
                }

                @Override
                public void onLost(Network network) {
                    if (!mState.started || !mState.hadWifi) return;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.postDelayed(mWifiLostRunnable, WIFI_LOST_RETRY_DELAY_MS);
                }
            };
            cm.registerNetworkCallback(wifiReq, mWifiNetworkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Failed to register network callbacks: " + e.getMessage());
        }
    }

    void unregisterNetworkCallbacks() {
        ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (mWifiNetworkCallback != null) {
            try {
                if (cm != null) cm.unregisterNetworkCallback(mWifiNetworkCallback);
            } catch (Exception ignored) {}
            mWifiNetworkCallback = null;
        }
        mMainHandler.removeCallbacks(mWifiLostRunnable);
    }

    boolean isWifiConnected() {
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
    // PTT
    // ---------------------------------------------------------------------------------------------

    /**
     * PTT means the modem is awake: send queued fixes right away (at most once a minute). If GPS is in
     * indoor/cold-failure backoff on 4G, the user is actively operating the radio: reset the backoff and
     * attempt a GPS fix now (throttled by a 15-minute cooldown).
     */
    void onPttActivity() {
        if (!mState.started) return;
        mMainHandler.post(() -> {
            if (!mState.started) return;
            long now = SystemClock.elapsedRealtime();
            if (mCallbacks.isConnected()) {
                // A PTT only wakes the modem when there is a connection to talk on.
                mState.lastModemActivityElapsedMs = now;
            }
            int queued = mCallbacks.queuedFixCount();
            if (shouldPingOnPtt(now, mLastPttPingElapsedMs, queued)) {
                mLastPttPingElapsedMs = now;
                Log.i(TAG, "PTT with " + queued + " queued fix(es); sending heartbeat now.");
                mCallbacks.requestHeartbeatNow();
            }
            mCallbacks.maybeInjectXtra();

            if (mCallbacks.isFixInProgress() || mState.coldFailures <= 0) return;
            if (isWifiConnected()) return;
            if (!backoffWakeAllowed(now, mLastPttWakeElapsedMs, PTT_WAKE_COOLDOWN_MS)) return;
            mLastPttWakeElapsedMs = now;
            Log.i(TAG, "PTT activity during GPS backoff (coldFailures=" + mState.coldFailures
                    + "); resetting backoff and starting GPS fix.");
            mCallbacks.resetBackoffAndSample("PTT");
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Serving cell
    // ---------------------------------------------------------------------------------------------

    /**
     * Main thread, as a heartbeat goes out (modem awake). During a GPS backoff on cellular, look up the
     * serving cell off the main thread; a new cell ends the backoff (see {@link ServingCellTracker}).
     */
    void maybeCheckServingCell() {
        if (mState.coldFailures <= 0 || mCallbacks.isFixInProgress() || mCellQueryRunning || isWifiConnected()) {
            return;
        }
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
        if (!mState.started || !mCellTracker.onServingCell(cell)) return;
        if (mCallbacks.isFixInProgress() || mState.coldFailures <= 0 || isWifiConnected()) return;
        long now = SystemClock.elapsedRealtime();
        if (!backoffWakeAllowed(now, mLastCellWakeElapsedMs, CELL_WAKE_COOLDOWN_MS)) return;
        mLastCellWakeElapsedMs = now;
        Log.i(TAG, "Serving cell changed (likely moving, coldFailures=" + mState.coldFailures
                + "); resetting backoff and starting GPS fix.");
        mCallbacks.resetBackoffAndSample("cell change");
    }
}
