package se.lublin.mumla.service;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.net.RustpttPingPayloadProvider;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.location.FixQueue;
import se.lublin.mumla.location.HealthSnapshot;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * The RustPTT payload of every TCP heartbeat: the queued fixes ({@link FixQueue}, drained until the
 * server acks them) and the device health. Installed through RustpttLink by MumlaService.
 */
public final class HeartbeatPayloadProvider implements RustpttPingPayloadProvider {
    private static final String TAG = "GpsBeaconManager";

    /** Inputs of the health snapshot. Read on the ping thread. */
    public interface HealthSource {
        int batteryPercent();

        boolean charging();

        int heartbeatIntervalS();

        @Nullable
        HumlaCoreMetrics coreMetrics();
    }

    private final Context mContext;
    private final HealthSource mHealth;
    /** Single thread: builds the queue (reads SharedPreferences) and performs all of its disk writes. */
    private final ExecutorService mFixQueueIo;
    private volatile FixQueue mFixQueue;

    public HeartbeatPayloadProvider(@NonNull Context context, @NonNull HealthSource health) {
        mContext = context;
        mHealth = health;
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

    /** Fixes waiting for a server ack (0 while the queue is still loading). */
    public int queuedCount() {
        FixQueue q = mFixQueue;
        return q != null ? q.size() : 0;
    }

    /** Queues a fix for the next heartbeat. {@code sourceTag} is only for the log. */
    public void enqueue(long timeMs, double lat, double lon, @Nullable Float accM, @Nullable Double altM,
                        int source, @NonNull String sourceTag) {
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

    /** Ping thread: health snapshot for the heartbeat. Must never throw (it would stop the pings). */
    private Mumble.RustpttHealth buildHealth() {
        try {
            TelemetryStore telemetry = TelemetryStore.getInstance(mContext);
            return HealthSnapshot.build(mHealth.batteryPercent(), mHealth.charging(), telemetry.getUptimeSeconds(),
                            mHealth.coreMetrics(), mHealth.heartbeatIntervalS())
                    .toBuilder()
                    .setPttLatencyMs(clampToInt(telemetry.getLatencyAvgMs(TelemetryCodes.PTT_KEYDOWN_TO_TX_MS)))
                    .setReconnects(clampToInt(telemetry.getCounter(TelemetryCodes.RECONNECT_ATTEMPT_TOTAL)))
                    .build();
        } catch (RuntimeException e) {
            Log.w(TAG, "Health snapshot failed: " + e.getMessage());
            return null;
        }
    }

    static int clampToInt(long v) {
        return (int) Math.max(0L, Math.min(v, Integer.MAX_VALUE));
    }
}
