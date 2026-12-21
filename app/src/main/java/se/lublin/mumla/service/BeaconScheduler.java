package se.lublin.mumla.service;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import se.lublin.humla.ConnectionState;
import se.lublin.humla.net.HumlaConnection;
import se.lublin.mumla.location.LeadTimeEstimator;
import se.lublin.mumla.location.SamplingPolicy;

/**
 * When the GPS wakes up. Connected: one exact allow-while-idle alarm switches GPS on
 * {@link LeadTimeEstimator#leadSeconds()} before the heartbeat the fix should ride, if
 * {@link SamplingPolicy} says that heartbeat gets a sample. Offline (connecting or auto-reconnecting):
 * the same alarm ticks at the last heartbeat interval and samples GPS only. Main thread.
 */
final class BeaconScheduler {
    private static final String TAG = "GpsBeaconManager";

    /** Offline wake-up period when no heartbeat interval has been learned yet. */
    static final long OFFLINE_DEFAULT_INTERVAL_MS = 300 * 1000L;

    private static final String ACTION_ALIGNED_WAKE = "se.lublin.mumla.action.GPS_ALIGNED_WAKE";
    private static final int ALIGNED_WAKE_REQUEST_CODE = 1002;
    // What the single pending wake alarm is for. One PendingIntent serves both, so they never coexist.
    private static final int WAKE_NONE = 0;
    private static final int WAKE_ALIGNED = 1;
    private static final int WAKE_OFFLINE = 2;

    /** What the scheduler needs from the beacon. */
    interface Callbacks {
        boolean isOffline();

        boolean isConnected();

        boolean isFixInProgress();

        void startSample(long anchorMs, String reason, boolean gpsOnly);

        /** A heartbeat is going out (modem awake): XTRA and the serving-cell check may run. */
        void onHeartbeatPlanned();
    }

    private final Context mContext;
    private final Handler mMainHandler;
    private final BeaconState mState;
    private final Callbacks mCallbacks;
    private final SamplingPolicy mSamplingPolicy = new SamplingPolicy();
    private BroadcastReceiver mAlignedWakeReceiver;
    private int mWakeMode = WAKE_NONE;
    private long mNextHeartbeatElapsedMs = 0L;

    private final HumlaConnection.HeartbeatListener mHeartbeatListener = this::onNextHeartbeat;

    BeaconScheduler(@NonNull Context context, @NonNull Handler mainHandler, @NonNull BeaconState state,
                    @NonNull Callbacks callbacks) {
        mContext = context;
        mMainHandler = mainHandler;
        mState = state;
        mCallbacks = callbacks;
    }

    HumlaConnection.HeartbeatListener heartbeatListener() {
        return mHeartbeatListener;
    }

    // ---------------------------------------------------------------------------------------------
    // Pure decisions
    // ---------------------------------------------------------------------------------------------

    /** On a connected transition, plan the aligned sample for a heartbeat notice that is still ahead. */
    static boolean shouldPlanAlignedOnConnect(boolean connected, long nextHeartbeatElapsedMs, long nowMs) {
        return connected && nextHeartbeatElapsedMs > nowMs;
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

    /** When GPS must be switched on for a heartbeat due at {@code heartbeatElapsedMs}; never in the past. */
    static long alignedWakeAtMs(long heartbeatElapsedMs, int leadSeconds, long nowElapsedMs) {
        return Math.max(nowElapsedMs, heartbeatElapsedMs - leadSeconds * 1000L);
    }

    // ---------------------------------------------------------------------------------------------
    // Heartbeat alignment
    // ---------------------------------------------------------------------------------------------

    /** Whether a sample started at {@code anchorMs} honours the 60 s minimum and the interval / backoff rules. */
    boolean isSampleAllowed(long anchorMs) {
        return mSamplingPolicy.shouldSample(anchorMs, mState.lastSampleAnchorMs, nextAllowedMs(), false);
    }

    private long nextAllowedMs() {
        return mState.lastSampleAnchorMs + mState.nextBeaconIntervalMs();
    }

    /** Ping thread: the next TCP heartbeat is expected at {@code heartbeatElapsedMs}. */
    private void onNextHeartbeat(long heartbeatElapsedMs, int intervalS) {
        mState.heartbeatIntervalS = intervalS;
        // Called as a heartbeat goes out (and at session start), so the modem is awake right now.
        mState.lastModemActivityElapsedMs = SystemClock.elapsedRealtime();
        mMainHandler.post(() -> planAlignedSample(heartbeatElapsedMs));
    }

    private void planAlignedSample(long heartbeatElapsedMs) {
        if (!mState.started) return;
        // Always remember the heartbeat: the ServerSync notice reaches the main looper before
        // onConnected flips the state to CONNECTED, and the connected transition plans it from here.
        mNextHeartbeatElapsedMs = heartbeatElapsedMs;
        // Still CONNECTING (see above), or a notice posted just before the connection dropped: the
        // offline ticks own the alarm until the state change runs.
        if (mCallbacks.isOffline()) return;
        mCallbacks.onHeartbeatPlanned();
        if (!isSampleAllowed(heartbeatElapsedMs)) {
            // Conditions are re-checked at the next heartbeat; no wake-up for a heartbeat we would skip.
            cancelWake();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        armWake(WAKE_ALIGNED, now + nextAlarmDelayMs(true, now, heartbeatElapsedMs,
                mState.leadTime.leadSeconds(), mState.heartbeatIntervalS));
    }

    /** Main thread, from the alarm broadcast (which holds a wakelock until this returns). */
    private void onWakeAlarm() {
        int mode = mWakeMode;
        mWakeMode = WAKE_NONE;
        if (!mState.started) return;
        if (mCallbacks.isOffline()) {
            onOfflineTick();
            return;
        }
        if (mode == WAKE_OFFLINE || mCallbacks.isFixInProgress()) return;
        long heartbeatElapsedMs = mNextHeartbeatElapsedMs;
        if (!isSampleAllowed(heartbeatElapsedMs)) return;
        mCallbacks.startSample(heartbeatElapsedMs, "heartbeat in "
                + Math.max(0L, heartbeatElapsedMs - SystemClock.elapsedRealtime()) / 1000L + "s", false);
    }

    /**
     * Logged in but not connected (connecting / auto-reconnecting): keep sampling so the track is not lost;
     * the queue (200 points) is sent once the connection is back. GPS only: no network location, no XTRA
     * unless on Wi-Fi, never a reconnect, so this never wakes 4G by itself.
     */
    private void onOfflineTick() {
        long now = SystemClock.elapsedRealtime();
        if (!mCallbacks.isFixInProgress() && isSampleAllowed(now)) {
            mCallbacks.startSample(now, "offline", true);
        }
        armWake(WAKE_OFFLINE, now + nextAlarmDelayMs(false, now, 0L, 0, mState.heartbeatIntervalS));
    }

    /**
     * Main thread: the connection state changed. While offline, start the offline ticks (once: repeated
     * reconnect attempts must not keep pushing the alarm out). Connected: the heartbeat notifications take
     * over the alarm. Logged out: no alarm.
     */
    void onConnectionStateChanged() {
        mMainHandler.post(() -> {
            if (!mState.started) return;
            if (mCallbacks.isOffline()) {
                if (mWakeMode != WAKE_OFFLINE) {
                    long now = SystemClock.elapsedRealtime();
                    long delayMs = nextAlarmDelayMs(false, now, 0L, 0, mState.heartbeatIntervalS);
                    Log.i(TAG, "Not connected; GPS-only offline sampling every " + (delayMs / 1000L) + "s.");
                    armWake(WAKE_OFFLINE, now + delayMs);
                }
            } else if (shouldPlanAlignedOnConnect(mCallbacks.isConnected(), mNextHeartbeatElapsedMs,
                    SystemClock.elapsedRealtime())) {
                // Replaces any offline wake (one PendingIntent). Whichever of this and the heartbeat
                // notice runs first, the later one plans with the same heartbeat time.
                planAlignedSample(mNextHeartbeatElapsedMs);
            } else if (mWakeMode == WAKE_OFFLINE || !mCallbacks.isConnected()) {
                cancelWake();
            }
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Alarm
    // ---------------------------------------------------------------------------------------------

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

    void cancelWake() {
        mWakeMode = WAKE_NONE;
        AlarmManager am = (AlarmManager) mContext.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = alignedWakeIntent(PendingIntent.FLAG_NO_CREATE);
        if (am != null && pi != null) {
            am.cancel(pi);
        }
    }

    void registerReceiver() {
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

    void unregisterReceiver() {
        if (mAlignedWakeReceiver != null) {
            try {
                mContext.unregisterReceiver(mAlignedWakeReceiver);
            } catch (Exception ignored) {}
            mAlignedWakeReceiver = null;
        }
    }
}
