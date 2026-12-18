package se.lublin.mumla.telemetry;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.mumla.util.AppExecutors;

/**
 * Low-overhead, zero-hot-path-GC telemetry store designed for memory-constrained
 * walkie-talkies (e.g., Anysecu G393 / 391 MB RAM).
 *
 * Memory budget: < 32 KB total:
 * - 128-slot primitive ring buffer for recent events (~4 KB)
 * - Bounded counter table (max 64 keys) using AtomicLong (~4 KB)
 * - Bounded latency bucket table (max 32 keys) using fixed histograms (~6 KB)
 * - Dirty-exit marker (SYS-402) + ref-counted 2s MainLooper watchdog (SYS-403)
 */
public final class TelemetryStore {
    private static final String TAG = "TelemetryStore";

    public static final int RING_CAPACITY = 128;
    private static final int MAX_COUNTERS = 64;
    private static final int MAX_LATENCIES = 32;
    private static final int MAX_METRICS_JSON_BYTES = 390;
    private static final long WATCHDOG_INTERVAL_MS = 2000L;
    private static final long WATCHDOG_STALL_THRESHOLD_MS = 2000L;

    // Unified error/event code constants
    public static final String EVENT_SYS_CRASH = "SYS-401";
    public static final String EVENT_SYS_DIRTY_EXIT = "SYS-402";
    public static final String EVENT_SYS_MAIN_LOOPER_STALL = "SYS-403";
    public static final String EVENT_SYS_GPS_TIMEOUT = "SYS-404";
    public static final String EVENT_SYS_HUB_FAIL = "SYS-405";
    public static final String EVENT_SYS_FGS_FALLBACK = "SYS-406";

    private static final String MARKER_PREFS_NAME = "mumla_telemetry_marker";
    private static final String KEY_SESSION_ALIVE = "session_alive";
    private static final String KEY_SESSION_VERSION = "session_version";
    private static final String KEY_SESSION_TS = "session_ts";

    private static volatile TelemetryStore sInstance;

    public interface Clock {
        long elapsedRealtime();
        long currentTimeMillis();
    }

    public interface MarkerStorage {
        boolean isAlive();
        @Nullable String getVersion();
        void setAlive(boolean alive, @Nullable String versionSha, long timestampMs);
    }

    public interface WatchdogDriver {
        void start(long intervalMs, @NonNull Runnable tick);
        void stop();
        void postToMain(@NonNull Runnable pong);
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long elapsedRealtime() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    };

    private static final class PrefsMarkerStorage implements MarkerStorage {
        private final SharedPreferences mPrefs;

        PrefsMarkerStorage(@NonNull Context appContext) {
            mPrefs = appContext.getSharedPreferences(MARKER_PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override
        public boolean isAlive() {
            return mPrefs.getBoolean(KEY_SESSION_ALIVE, false);
        }

        @Nullable
        @Override
        public String getVersion() {
            return mPrefs.getString(KEY_SESSION_VERSION, null);
        }

        @Override
        public void setAlive(boolean alive, @Nullable String versionSha, long timestampMs) {
            SharedPreferences.Editor editor = mPrefs.edit()
                    .putBoolean(KEY_SESSION_ALIVE, alive)
                    .putLong(KEY_SESSION_TS, timestampMs);
            if (versionSha != null) {
                editor.putString(KEY_SESSION_VERSION, versionSha);
            }
            editor.apply();
        }
    }

    private static final class AndroidWatchdogDriver implements WatchdogDriver {
        private ScheduledFuture<?> mFuture;

        @Override
        public synchronized void start(long intervalMs, @NonNull Runnable tick) {
            if (mFuture != null) {
                return;
            }
            mFuture = AppExecutors.scheduled().scheduleWithFixedDelay(
                    tick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public synchronized void stop() {
            if (mFuture != null) {
                mFuture.cancel(false);
                mFuture = null;
            }
        }

        @Override
        public void postToMain(@NonNull Runnable pong) {
            Handler handler = AppExecutors.mainHandler();
            handler.post(pong);
        }
    }

    /**
     * Fixed-bucket latency tracker with zero per-sample allocations.
     * Buckets (ms): [0..49], [50..119], [120..249], [250..499], [500..999], [>=1000]
     */
    static final class LatencyStats {
        final AtomicLong count = new AtomicLong(0L);
        final AtomicLong sumMs = new AtomicLong(0L);
        final AtomicLong maxMs = new AtomicLong(0L);
        final AtomicLong lastMs = new AtomicLong(0L);
        final AtomicLong[] buckets = new AtomicLong[] {
                new AtomicLong(), new AtomicLong(), new AtomicLong(),
                new AtomicLong(), new AtomicLong(), new AtomicLong()
        };

        void record(long ms) {
            long clamped = Math.max(0L, ms);
            count.incrementAndGet();
            sumMs.addAndGet(clamped);
            lastMs.set(clamped);
            long prevMax;
            while (clamped > (prevMax = maxMs.get())) {
                if (maxMs.compareAndSet(prevMax, clamped)) {
                    break;
                }
            }
            int idx;
            if (clamped < 50L) idx = 0;
            else if (clamped < 120L) idx = 1;
            else if (clamped < 250L) idx = 2;
            else if (clamped < 500L) idx = 3;
            else if (clamped < 1000L) idx = 4;
            else idx = 5;
            buckets[idx].incrementAndGet();
        }

        long avgMs() {
            long c = count.get();
            return c > 0L ? (sumMs.get() / c) : 0L;
        }
    }

    private final Clock mClock;
    @Nullable
    private final MarkerStorage mMarkerStorage;
    private final WatchdogDriver mWatchdogDriver;
    private final long mStartElapsedMs;

    // Primitive parallel-array ring buffer (zero GC on recordEvent)
    private final Object mRingLock = new Object();
    private final long[] mEventElapsedMs = new long[RING_CAPACITY];
    private final String[] mEventCodes = new String[RING_CAPACITY];
    private final int[] mEventArg1 = new int[RING_CAPACITY];
    private final int[] mEventArg2 = new int[RING_CAPACITY];
    private int mEventHead = 0;
    private int mEventCount = 0;

    private final ConcurrentHashMap<String, AtomicLong> mCounters = new ConcurrentHashMap<>(MAX_COUNTERS);
    private final ConcurrentHashMap<String, LatencyStats> mLatencies = new ConcurrentHashMap<>(MAX_LATENCIES);

    private final AtomicBoolean mDirtyChecked = new AtomicBoolean(false);
    private volatile boolean mHadDirtyExit = false;
    @Nullable
    private volatile String mLastDirtyVersion = null;

    // Ref-counted MainLooper watchdog (pre-allocated Runnables -> zero GC per tick)
    private final AtomicInteger mWatchdogRefCount = new AtomicInteger(0);
    private final AtomicLong mLastPingSentMs = new AtomicLong(0L);
    private final AtomicLong mLastPongReceivedMs = new AtomicLong(0L);
    private final AtomicBoolean mPingPending = new AtomicBoolean(false);

    private final Runnable mWatchdogPongRunnable = new Runnable() {
        @Override
        public void run() {
            mLastPongReceivedMs.set(mClock.elapsedRealtime());
            mPingPending.set(false);
        }
    };

    private final Runnable mWatchdogTickRunnable = new Runnable() {
        @Override
        public void run() {
            long now = mClock.elapsedRealtime();
            if (mPingPending.get()) {
                long stallMs = now - mLastPingSentMs.get();
                if (stallMs >= WATCHDOG_STALL_THRESHOLD_MS) {
                    int clampedStall = (int) Math.min(Integer.MAX_VALUE, stallMs);
                    recordEvent(EVENT_SYS_MAIN_LOOPER_STALL, clampedStall, 0);
                    incrementCounter("sys_main_looper_stall_total");
                }
                return;
            }
            mLastPingSentMs.set(now);
            mPingPending.set(true);
            try {
                mWatchdogDriver.postToMain(mWatchdogPongRunnable);
            } catch (Exception e) {
                mPingPending.set(false);
            }
        }
    };

    public static TelemetryStore getInstance(@Nullable Context context) {
        TelemetryStore inst = sInstance;
        if (inst == null) {
            synchronized (TelemetryStore.class) {
                inst = sInstance;
                if (inst == null) {
                    Context appCtx = context != null ? context.getApplicationContext() : null;
                    MarkerStorage storage = appCtx != null ? new PrefsMarkerStorage(appCtx) : null;
                    inst = new TelemetryStore(SYSTEM_CLOCK, storage, new AndroidWatchdogDriver());
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    TelemetryStore(@NonNull Clock clock,
                   @Nullable MarkerStorage markerStorage,
                   @NonNull WatchdogDriver watchdogDriver) {
        mClock = clock;
        mMarkerStorage = markerStorage;
        mWatchdogDriver = watchdogDriver;
        mStartElapsedMs = clock.elapsedRealtime();
    }

    public void recordEvent(String code, int arg1, int arg2) {
        if (code == null || code.isEmpty()) {
            return;
        }
        long now = mClock.elapsedRealtime();
        synchronized (mRingLock) {
            mEventElapsedMs[mEventHead] = now;
            mEventCodes[mEventHead] = code;
            mEventArg1[mEventHead] = arg1;
            mEventArg2[mEventHead] = arg2;
            mEventHead = (mEventHead + 1) % RING_CAPACITY;
            if (mEventCount < RING_CAPACITY) {
                mEventCount++;
            }
        }
    }

    public void incrementCounter(String name) {
        addCounter(name, 1L);
    }

    public void addCounter(String name, long delta) {
        if (name == null || name.isEmpty() || delta == 0L) {
            return;
        }
        AtomicLong counter = mCounters.get(name);
        if (counter == null) {
            if (mCounters.size() >= MAX_COUNTERS) {
                return;
            }
            AtomicLong created = new AtomicLong(0L);
            AtomicLong existing = mCounters.putIfAbsent(name, created);
            counter = existing != null ? existing : created;
        }
        counter.addAndGet(delta);
    }

    public long getCounter(@NonNull String name) {
        AtomicLong counter = mCounters.get(name);
        return counter != null ? counter.get() : 0L;
    }

    /** Average of a latency recorded with {@link #recordLatencyMs}, or 0 when nothing was recorded. */
    public long getLatencyAvgMs(@NonNull String name) {
        LatencyStats stats = mLatencies.get(name);
        return stats != null ? stats.avgMs() : 0L;
    }

    /** Seconds since this process created the store. */
    public long getUptimeSeconds() {
        return Math.max(0L, (mClock.elapsedRealtime() - mStartElapsedMs) / 1000L);
    }

    public void recordLatencyMs(String name, long durationMs) {
        if (name == null || name.isEmpty()) {
            return;
        }
        LatencyStats stats = mLatencies.get(name);
        if (stats == null) {
            if (mLatencies.size() >= MAX_LATENCIES) {
                return;
            }
            LatencyStats created = new LatencyStats();
            LatencyStats existing = mLatencies.putIfAbsent(name, created);
            stats = existing != null ? existing : created;
        }
        stats.record(durationMs);
    }

    /**
     * Marks the current session as alive and checks whether the previous session terminated
     * unexpectedly without calling {@link #markSessionCleanExit()} (e.g., Native SIGSEGV or LMK).
     */
    public void markSessionAlive(String versionSha) {
        if (mMarkerStorage == null) {
            return;
        }
        try {
            if (mDirtyChecked.compareAndSet(false, true)) {
                if (mMarkerStorage.isAlive()) {
                    mHadDirtyExit = true;
                    mLastDirtyVersion = mMarkerStorage.getVersion();
                    recordEvent(EVENT_SYS_DIRTY_EXIT, 1, 0);
                    incrementCounter("sys_dirty_exit_total");
                    Log.w(TAG, "Detected previous dirty exit (prevVersion=" + mLastDirtyVersion + ")");
                }
            }
            mMarkerStorage.setAlive(true, versionSha, mClock.currentTimeMillis());
        } catch (Exception e) {
            Log.w(TAG, "Failed to update session alive marker", e);
        }
    }

    public void markSessionCleanExit() {
        if (mMarkerStorage == null) {
            return;
        }
        try {
            mMarkerStorage.setAlive(false, null, mClock.currentTimeMillis());
        } catch (Exception e) {
            Log.w(TAG, "Failed to clear session alive marker", e);
        }
    }

    public boolean hadDirtyExit() {
        return mHadDirtyExit;
    }

    @Nullable
    public String getLastDirtyVersion() {
        return mLastDirtyVersion;
    }

    public int getRecentEventCount() {
        synchronized (mRingLock) {
            return mEventCount;
        }
    }

    /**
     * Starts the 2s MainLooper stall watchdog (reference-counted).
     * Should only be held while foreground UI is visible or PTT is active.
     */
    public void startMainLooperWatchdog() {
        if (mWatchdogRefCount.incrementAndGet() == 1) {
            mPingPending.set(false);
            mLastPongReceivedMs.set(mClock.elapsedRealtime());
            mWatchdogDriver.start(WATCHDOG_INTERVAL_MS, mWatchdogTickRunnable);
        }
    }

    public void stopMainLooperWatchdog() {
        while (true) {
            int cur = mWatchdogRefCount.get();
            if (cur <= 0) {
                return;
            }
            if (mWatchdogRefCount.compareAndSet(cur, cur - 1)) {
                if (cur - 1 == 0) {
                    mWatchdogDriver.stop();
                    mPingPending.set(false);
                }
                return;
            }
        }
    }

    /**
     * Produces a compact (< 400 bytes) JSON object for piggybacking on periodic POST /gps heartbeats.
     */
    @NonNull
    public JSONObject toMetricsJson(@Nullable HumlaCoreMetrics coreMetrics) {
        JSONObject obj = new JSONObject();
        try {
            long uptimeSec = Math.max(0L, (mClock.elapsedRealtime() - mStartElapsedMs) / 1000L);
            obj.put("up", uptimeSec);

            putIfPositive(obj, "dirty", getCounter("sys_dirty_exit_total"));
            putIfPositive(obj, "fgs_fb", getCounter("fgs_fallback_notif_total"));
            putIfPositive(obj, "reconn", getCounter("reconnect_attempt_total"));
            putIfPositive(obj, "disc", getCounter("disconnect_total"));
            putIfPositive(obj, "ptt_ok", getCounter("ptt_granted_total"));
            putIfPositive(obj, "ptt_rej", getCounter("ptt_reject_total"));
            putIfPositive(obj, "stall", getCounter("sys_main_looper_stall_total"));

            LatencyStats pttLatency = mLatencies.get("ptt_keydown_to_tx_ms");
            if (pttLatency != null && pttLatency.count.get() > 0L) {
                obj.put("ptt_ms", pttLatency.avgMs());
            }

            if (coreMetrics != null) {
                obj.put("udp", coreMetrics.usingUdp ? 1 : 0);
                if (coreMetrics.tcpRttAvgUs > 0L) {
                    obj.put("tcp_rtt", coreMetrics.tcpRttAvgUs / 1000L);
                }
                if (coreMetrics.udpRttAvgUs > 0L) {
                    obj.put("udp_rtt", coreMetrics.udpRttAvgUs / 1000L);
                }
                putIfPositive(obj, "rx_ok", coreMetrics.rxGood);
                putIfPositive(obj, "rx_lost", coreMetrics.rxLost);
                putIfPositive(obj, "rx_err", coreMetrics.rxDecryptErrors);
                putIfPositive(obj, "udp_fb", coreMetrics.udpFallbackCount);
                putIfPositive(obj, "ping_to", coreMetrics.pingTimeoutCount);
                putIfPositive(obj, "aud_ur", coreMetrics.audioTrackUnderrunCount);
                putIfPositive(obj, "aud_err", coreMetrics.audioInputReadErrors + coreMetrics.audioTrackWriteErrors);
            }

            // Guarantee strictly < 400 bytes even if counters grow to large digits
            trimToBudget(obj, MAX_METRICS_JSON_BYTES);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    private static void putIfPositive(@NonNull JSONObject obj, @NonNull String key, long val) throws JSONException {
        if (val > 0L) {
            obj.put(key, val);
        }
    }

    private static void trimToBudget(@NonNull JSONObject obj, int maxBytes) {
        String[] optionalKeys = {
                "aud_err", "aud_ur", "ping_to", "udp_fb", "rx_err",
                "ptt_ms", "stall", "ptt_rej", "ptt_ok", "rx_ok"
        };
        for (String key : optionalKeys) {
            if (obj.toString().getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
                return;
            }
            obj.remove(key);
        }
    }

    /**
     * Produces a human-readable diagnostic summary for RemoteLogUploader and CrashLogHandler.
     */
    @NonNull
    public String formatDiagnosticSummary(@Nullable HumlaCoreMetrics coreMetrics) {
        StringBuilder sb = new StringBuilder(2048);
        long nowElapsed = mClock.elapsedRealtime();
        long uptimeSec = Math.max(0L, (nowElapsed - mStartElapsedMs) / 1000L);

        sb.append("--- TELEMETRY SUMMARY ---\n");
        sb.append("Uptime: ").append(uptimeSec).append("s");
        if (mHadDirtyExit) {
            sb.append(" | DIRTY_EXIT_DETECTED(prev=")
                    .append(mLastDirtyVersion != null ? mLastDirtyVersion : "unknown")
                    .append(')');
        }
        sb.append('\n');

        if (coreMetrics != null) {
            sb.append("HumlaCore: udp=").append(coreMetrics.usingUdp)
                    .append(" tcpRttAvg=").append(coreMetrics.tcpRttAvgUs / 1000L).append("ms")
                    .append(" udpRttAvg=").append(coreMetrics.udpRttAvgUs / 1000L).append("ms")
                    .append(" udpFallback=").append(coreMetrics.udpFallbackCount)
                    .append(" pingTimeout=").append(coreMetrics.pingTimeoutCount).append('\n');
            sb.append("CryptRx: good=").append(coreMetrics.rxGood)
                    .append(" late=").append(coreMetrics.rxLate)
                    .append(" lost=").append(coreMetrics.rxLost)
                    .append(" resync=").append(coreMetrics.rxResync)
                    .append(" decryptErr=").append(coreMetrics.rxDecryptErrors).append('\n');
            sb.append("CryptTxRemote: good=").append(coreMetrics.txRemoteGood)
                    .append(" late=").append(coreMetrics.txRemoteLate)
                    .append(" lost=").append(coreMetrics.txRemoteLost).append('\n');
            sb.append("Audio: inReadErr=").append(coreMetrics.audioInputReadErrors)
                    .append(" trackUnderrun=").append(coreMetrics.audioTrackUnderrunCount)
                    .append(" trackWriteErr=").append(coreMetrics.audioTrackWriteErrors)
                    .append(" jitterMiss=").append(coreMetrics.jitterMissingFrames)
                    .append(" encAvgUs=").append(coreMetrics.opusEncodeAvgUs)
                    .append(" decAvgUs=").append(coreMetrics.opusDecodeAvgUs).append('\n');
        }

        if (!mCounters.isEmpty()) {
            List<String> keys = new ArrayList<>(mCounters.keySet());
            Collections.sort(keys);
            sb.append("Counters:");
            for (String k : keys) {
                AtomicLong v = mCounters.get(k);
                if (v != null && v.get() != 0L) {
                    sb.append(' ').append(k).append('=').append(v.get());
                }
            }
            sb.append('\n');
        }

        if (!mLatencies.isEmpty()) {
            List<String> keys = new ArrayList<>(mLatencies.keySet());
            Collections.sort(keys);
            sb.append("Latencies:\n");
            for (String k : keys) {
                LatencyStats st = mLatencies.get(k);
                if (st == null || st.count.get() == 0L) continue;
                sb.append("  ").append(k)
                        .append(": n=").append(st.count.get())
                        .append(" avg=").append(st.avgMs()).append("ms")
                        .append(" max=").append(st.maxMs.get()).append("ms")
                        .append(" last=").append(st.lastMs.get()).append("ms")
                        .append(" b=[")
                        .append(st.buckets[0].get()).append(',')
                        .append(st.buckets[1].get()).append(',')
                        .append(st.buckets[2].get()).append(',')
                        .append(st.buckets[3].get()).append(',')
                        .append(st.buckets[4].get()).append(',')
                        .append(st.buckets[5].get()).append("]\n");
            }
        }

        sb.append("RecentEvents (last ");
        synchronized (mRingLock) {
            int showCount = Math.min(mEventCount, 32);
            sb.append(showCount).append('/').append(mEventCount).append("):\n");
            int start = (mEventHead - showCount + RING_CAPACITY) % RING_CAPACITY;
            for (int i = 0; i < showCount; i++) {
                int idx = (start + i) % RING_CAPACITY;
                long ageMs = Math.max(0L, nowElapsed - mEventElapsedMs[idx]);
                sb.append(String.format(Locale.US, "  -%dms %s(%d,%d)\n",
                        ageMs, mEventCodes[idx], mEventArg1[idx], mEventArg2[idx]));
            }
        }
        return sb.toString();
    }
}
