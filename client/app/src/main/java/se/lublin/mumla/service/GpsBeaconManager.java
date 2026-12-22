package se.lublin.mumla.service;

import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.net.HumlaConnection;
import se.lublin.humla.net.RustpttPingPayloadProvider;
import se.lublin.mumla.location.FixConverger;
import se.lublin.mumla.location.FixQueue;
import se.lublin.mumla.location.LeadTimeEstimator;
import se.lublin.mumla.location.SamplingPolicy;
import se.lublin.mumla.util.AppExecutors;

/**
 * Low-power GPS sampler for ski walkie-talkies. Fixes ride the Mumble TCP heartbeat:
 * 1. {@link HumlaConnection} reports when the next heartbeat is due. An exact allow-while-idle alarm
 *    ({@link BeaconScheduler}) switches GPS on {@link LeadTimeEstimator#leadSeconds()} earlier so the fix
 *    can ride that heartbeat.
 * 2. {@link SamplingPolicy} (60 s minimum, plus the Wi-Fi / no-sky / failure / battery / stationary
 *    intervals of {@link BeaconState#nextBeaconIntervalMs()}) decides whether a heartbeat gets a sample.
 * 3. GPS fixes ({@link GpsFixAcquirer}) are refined by {@link FixConverger} and stored in {@link FixQueue}
 *    ({@link HeartbeatPayloadProvider}), which every heartbeat drains until the server acks them. The
 *    heartbeat never waits for GPS.
 * 4. PTT sends a heartbeat early when fixes are queued; the server's REPORT_NOW samples immediately
 *    (ignoring intervals and backoff) and sends a heartbeat once the fix is done or timed out.
 * 5. While logged in but not connected, the same alarm ticks at the last heartbeat interval (300 s if
 *    none was learned) and samples GPS only, so the track is queued and sent after reconnecting.
 * Wi-Fi, serving-cell and PTT hints ({@link MotionHints}) end a GPS failure backoff.
 */
public class GpsBeaconManager {
    private static final String TAG = "GpsBeaconManager";

    private static volatile GpsBeaconManager sInstance;

    private final Context mContext;
    private final Handler mMainHandler;
    private final BeaconState mState = new BeaconState();
    private final HeartbeatPayloadProvider mPayloadProvider;
    private final GpsFixAcquirer mAcquirer;
    private final BeaconScheduler mScheduler;
    private final MotionHints mHints;

    private volatile ConnectionView mView;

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
        mPayloadProvider = new HeartbeatPayloadProvider(context, new HeartbeatPayloadProvider.HealthSource() {
            @Override
            public int batteryPercent() {
                return mState.batteryPercent;
            }

            @Override
            public boolean charging() {
                return mState.charging;
            }

            @Override
            public int heartbeatIntervalS() {
                return mState.heartbeatIntervalS;
            }

            @Override
            public HumlaCoreMetrics coreMetrics() {
                ConnectionView view = mView;
                return view != null ? view.coreMetrics() : null;
            }
        });
        mHints = new MotionHints(context, mMainHandler, mState, new MotionHints.Callbacks() {
            @Override
            public boolean isConnected() {
                return GpsBeaconManager.this.isConnected();
            }

            @Override
            public boolean isFixInProgress() {
                return mAcquirer.isFixInProgress();
            }

            @Override
            public void cancelFix() {
                mAcquirer.cancel();
            }

            @Override
            public void maybeInjectXtra() {
                mAcquirer.maybeInjectXtra();
            }

            @Override
            public int queuedFixCount() {
                return mPayloadProvider.queuedCount();
            }

            @Override
            public void requestHeartbeatNow() {
                sendHeartbeatNow();
            }

            @Override
            public void resetBackoffAndSample(String reason) {
                GpsBeaconManager.this.resetBackoffAndSample(reason);
            }
        });
        mAcquirer = new GpsFixAcquirer(context, mMainHandler, mState, new GpsFixAcquirer.Callbacks() {
            @Override
            public boolean isWifiConnected() {
                return mHints.isWifiConnected();
            }

            @Override
            public void onFix(@NonNull Location loc, @NonNull String sourceTag) {
                enqueueFix(loc, sourceTag);
            }

            @Override
            public void onSampleEnded() {
                finishReportNow();
            }
        });
        mScheduler = new BeaconScheduler(context, mMainHandler, mState, new BeaconScheduler.Callbacks() {
            @Override
            public boolean isOffline() {
                return GpsBeaconManager.this.isOffline();
            }

            @Override
            public boolean isConnected() {
                return GpsBeaconManager.this.isConnected();
            }

            @Override
            public boolean isFixInProgress() {
                return mAcquirer.isFixInProgress();
            }

            @Override
            public void startSample(long anchorMs, String reason, boolean gpsOnly) {
                GpsBeaconManager.this.startSample(anchorMs, reason, gpsOnly);
            }

            @Override
            public void onHeartbeatPlanned() {
                mAcquirer.maybeInjectXtra();
                mHints.maybeCheckServingCell();
            }
        });
    }

    /** Payload (queued fixes + health) for every TCP heartbeat; set on each new connection. */
    public RustpttPingPayloadProvider payloadProvider() {
        return mPayloadProvider;
    }

    /** Heartbeat timing listener; set on each new connection. */
    public HumlaConnection.HeartbeatListener heartbeatListener() {
        return mScheduler.heartbeatListener();
    }

    public synchronized void start(ConnectionView view) {
        mView = view;
        if (mState.started) {
            return;
        }
        mState.started = true;
        mState.hadWifi = mHints.isWifiConnected();
        mState.leadTime = new LeadTimeEstimator(DeviceRole.current(mContext) == DeviceRole.RADIO && !mState.hadWifi);
        mHints.registerNetworkCallbacks();
        mScheduler.registerReceiver();
        Log.i(TAG, "GpsBeaconManager started (heartbeat-aligned, lead=" + mState.leadTime.leadSeconds()
                + "s, wifi=" + mState.hadWifi + ")");
    }

    public synchronized void stop() {
        if (!mState.started) return;
        mState.started = false;
        mHints.unregisterNetworkCallbacks();
        mScheduler.cancelWake();
        mScheduler.unregisterReceiver();
        mAcquirer.cancel();
        mState.reportNowPending = false;
        mView = null;
        Log.i(TAG, "GpsBeaconManager stopped.");
    }

    /** Main thread: the connection state changed (see {@link BeaconScheduler#onConnectionStateChanged()}). */
    public void onConnectionStateChanged() {
        mScheduler.onConnectionStateChanged();
    }

    public void updateBatteryStatus(int percent, boolean isCharging) {
        mState.batteryPercent = percent;
        mState.charging = isCharging;
    }

    public void triggerImmediateBeacon(String reasonTag) {
        if (!mState.started) return;
        Log.i(TAG, "Immediate GPS beacon requested: " + reasonTag);
        mMainHandler.post(() -> {
            if (!mState.started || mAcquirer.isFixInProgress()) return;
            startSample(SystemClock.elapsedRealtime(), reasonTag, isOffline());
        });
    }

    /**
     * Server REPORT_NOW: locate right away ignoring interval and backoff (with convergence), then send a
     * heartbeat as soon as the fix is done or has timed out.
     */
    public void reportNow() {
        mMainHandler.post(() -> {
            if (!mState.started) return;
            mState.reportNowPending = true;
            if (mAcquirer.isFixInProgress()) {
                Log.i(TAG, "REPORT_NOW during an active fix; heartbeat follows when it ends.");
                return;
            }
            Log.i(TAG, "REPORT_NOW: sampling immediately.");
            startSample(SystemClock.elapsedRealtime(), "REPORT_NOW", false);
            if (!mAcquirer.isFixInProgress()) {
                // No permission or providers off: the sample finished synchronously.
                finishReportNow();
            }
        });
    }

    /** PTT: see {@link MotionHints#onPttActivity()}. */
    public void onPttActivity() {
        mHints.onPttActivity();
    }

    // ---------------------------------------------------------------------------------------------
    // Sampling
    // ---------------------------------------------------------------------------------------------

    /** @param gpsOnly offline: no network location provider, so the sample never uses mobile data */
    private void startSample(long anchorMs, String reason, boolean gpsOnly) {
        mState.lastSampleAnchorMs = anchorMs;
        mAcquirer.sample(reason, gpsOnly);
    }

    /** Immediate sample that still honours the 60 s minimum and the interval / backoff rules. */
    private void sampleNowIfAllowed(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (mAcquirer.isFixInProgress() || !mScheduler.isSampleAllowed(now)) {
            return;
        }
        startSample(now, reason, isOffline());
    }

    /** A sign of movement (Wi-Fi lost, new cell, PTT): end the failure backoff and sample if allowed. */
    private void resetBackoffAndSample(String reason) {
        mState.resetBackoff(SystemClock.elapsedRealtime());
        sampleNowIfAllowed(reason);
    }

    private void finishReportNow() {
        if (!mState.reportNowPending) return;
        mState.reportNowPending = false;
        Log.i(TAG, "REPORT_NOW done; sending heartbeat now.");
        sendHeartbeatNow();
    }

    private void enqueueFix(Location loc, String sourceTag) {
        mPayloadProvider.enqueue(loc.getTime(), loc.getLatitude(), loc.getLongitude(),
                loc.hasAccuracy() ? loc.getAccuracy() : null,
                loc.hasAltitude() ? loc.getAltitude() : null,
                GpsFixAcquirer.sourceForTag(sourceTag), sourceTag);
    }

    // ---------------------------------------------------------------------------------------------
    // Connection
    // ---------------------------------------------------------------------------------------------

    private boolean isOffline() {
        ConnectionView view = mView;
        return view != null && view.isOffline();
    }

    private boolean isConnected() {
        ConnectionView view = mView;
        return view != null && view.isConnected();
    }

    private void sendHeartbeatNow() {
        ConnectionView view = mView;
        if (view != null) {
            view.requestHeartbeatNow();
        }
    }
}
