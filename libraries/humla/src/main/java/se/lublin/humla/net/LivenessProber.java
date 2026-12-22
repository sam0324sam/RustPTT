package se.lublin.humla.net;

import android.util.Log;

import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The one "is the server still there?" prober of a {@link HumlaConnection}. It owns the pong
 * token and monitor, the pending probes and the ping burst they send, and offers the three
 * checks the connection needs; each keeps its own criterion and its own reaction:
 *
 * <ul>
 *   <li>{@link #probeAnyData}: the PTT liveness gate. Any data from the server answers alive;
 *       silence answers dead through the callback and tears the connection down.</li>
 *   <li>{@link #probePongOrReconnect}: after a network switch. Only a TCP pong counts; silence
 *       tears the connection down, nothing is reported.</li>
 *   <li>{@link #pingAndAwaitPong}: the adaptive-heartbeat control sample. Blocking, TCP pong
 *       only, never tears anything down.</li>
 * </ul>
 *
 * Pings go out on the connection's ping executor, in the same order and with the same
 * timeouts and log text as before this class existed.
 */
final class LivenessProber {
    /** Same tag as the connection's own log lines. */
    private static final String TAG = HumlaConnection.class.getName();

    /** What the prober needs from the connection. */
    interface Link {
        boolean isConnected();

        boolean isConnectedAndSynced();

        /** The ping executor, or null when it is gone or shut down. */
        Scheduler scheduler();

        /** Connection clock in microseconds (ping timestamps). */
        long elapsedUs();

        /** {@code SystemClock.elapsedRealtime()}. */
        long nowMs();

        /** A UDP ping (unless voice is forced onto TCP or UDP is down), then a TCP ping. */
        void sendPingBurst(long nowUs);

        /** A TCP ping only. */
        void sendTcpPing(long nowUs);

        /** Counts a ping timeout and tears the connection down (NETWORK_LOST). */
        void failProbe(String reason);
    }

    /** The slice of a ScheduledExecutorService the prober uses; both may throw Rejected. */
    interface Scheduler {
        void execute(Runnable task);

        Future<?> schedule(Runnable task, long delayMs);

        static Scheduler of(ScheduledExecutorService executor) {
            if (executor == null || executor.isShutdown()) {
                return null;
            }
            return new Scheduler() {
                @Override
                public void execute(Runnable task) {
                    executor.execute(task);
                }

                @Override
                public Future<?> schedule(Runnable task, long delayMs) {
                    return executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
                }
            };
        }
    }

    private static final class AnyDataProbe {
        final HumlaConnection.LivenessCallback callback;
        final long startMs;
        volatile Future<?> timeout;

        AnyDataProbe(HumlaConnection.LivenessCallback callback, long startMs) {
            this.callback = callback;
            this.startMs = startMs;
        }
    }

    private final Link mLink;
    private final AtomicReference<AnyDataProbe> mAnyDataProbe = new AtomicReference<>();
    /** The network-switch probe's timeout; guarded by the connection's lock (see callers). */
    private Future<?> mPongProbeTask;
    private final AtomicLong mLastPongToken = new AtomicLong(0);
    /** Notified on every TCP pong; see {@link #pingAndAwaitPong(long)}. */
    private final Object mPongMonitor = new Object();

    LivenessProber(Link link) {
        mLink = link;
    }

    /** A TCP pong arrived. */
    void onPong() {
        mLastPongToken.incrementAndGet();
        synchronized (mPongMonitor) {
            mPongMonitor.notifyAll();
        }
    }

    /** Anything arrived from the server: answers a pending {@link #probeAnyData} alive. */
    void onServerData() {
        AnyDataProbe probe = mAnyDataProbe.get();
        if (probe != null && mAnyDataProbe.compareAndSet(probe, null)) {
            finish(probe, true);
        }
    }

    private void finish(AnyDataProbe probe, boolean alive) {
        Future<?> t = probe.timeout;
        if (t != null) {
            t.cancel(false);
        }
        probe.callback.onLivenessResult(alive, mLink.nowMs() - probe.startMs);
    }

    /**
     * Pings the server now; the first data back answers alive. If nothing arrives within
     * timeoutMs, answers dead and tears the connection down so it reconnects; {@link #cancel}
     * (disconnect) also answers dead. A newer probe replaces an older one.
     *
     * @return false if not connected, in which case the callback is never called.
     */
    boolean probeAnyData(long timeoutMs, HumlaConnection.LivenessCallback callback) {
        Scheduler executor = mLink.scheduler();
        if (!mLink.isConnectedAndSynced() || executor == null) {
            return false;
        }
        final AnyDataProbe probe = new AnyDataProbe(callback, mLink.nowMs());
        AnyDataProbe previous = mAnyDataProbe.getAndSet(probe);
        if (previous != null) {
            Future<?> t = previous.timeout;
            if (t != null) {
                t.cancel(false);
            }
        }
        try {
            executor.execute(() -> {
                if (!mLink.isConnectedAndSynced()) {
                    return;
                }
                mLink.sendPingBurst(mLink.elapsedUs());
            });
            probe.timeout = executor.schedule(() -> {
                if (!mAnyDataProbe.compareAndSet(probe, null)) {
                    return;
                }
                Log.w(TAG, "Liveness probe: no answer in " + timeoutMs + " ms; forcing reconnect");
                probe.callback.onLivenessResult(false, mLink.nowMs() - probe.startMs);
                if (mLink.isConnected()) {
                    mLink.failProbe("Liveness probe timed out");
                }
            }, timeoutMs);
        } catch (RejectedExecutionException e) {
            mAnyDataProbe.compareAndSet(probe, null);
            Log.w(TAG, "Liveness probe rejected", e);
            return false;
        }
        return true;
    }

    /**
     * Pings the server now (e.g. the OS switched networks); if no TCP pong arrives within
     * timeoutMs, tears the connection down so it reconnects instead of stalling on a half-open
     * socket. A newer call replaces the pending one. Callers hold the connection's lock.
     */
    void probePongOrReconnect(long timeoutMs) {
        Scheduler executor = mLink.scheduler();
        if (!mLink.isConnectedAndSynced() || executor == null) {
            return;
        }
        final long baselineToken = mLastPongToken.get();
        final long nowUs = mLink.elapsedUs();
        Log.i(TAG, "Triggering rapid network switch ping probe (timeout=" + timeoutMs + "ms)");

        if (mPongProbeTask != null) {
            mPongProbeTask.cancel(false);
        }

        try {
            executor.execute(() -> {
                if (!mLink.isConnectedAndSynced()) {
                    return;
                }
                mLink.sendPingBurst(nowUs);
            });
            mPongProbeTask = executor.schedule(() -> {
                if (mLink.isConnectedAndSynced() && mLastPongToken.get() == baselineToken) {
                    Log.w(TAG, "Rapid network switch ping probe timed out; forcing reconnect.");
                    mLink.failProbe("Network switch ping probe timed out");
                }
            }, timeoutMs);
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "Failed scheduling network probe", e);
        }
    }

    /**
     * Sends an extra TCP ping and waits for the next pong. Blocking; call only from a
     * background thread (never the ping executor or main thread).
     *
     * @return round-trip time in milliseconds, or -1 if no pong arrived within the timeout.
     */
    long pingAndAwaitPong(long timeoutMs) throws InterruptedException {
        Scheduler executor = mLink.scheduler();
        if (!mLink.isConnectedAndSynced() || executor == null) {
            return -1L;
        }
        final long baselineToken = mLastPongToken.get();
        final long start = mLink.nowMs();
        try {
            executor.execute(() -> {
                if (mLink.isConnectedAndSynced()) {
                    mLink.sendTcpPing(mLink.elapsedUs());
                }
            });
        } catch (RejectedExecutionException e) {
            return -1L;
        }
        synchronized (mPongMonitor) {
            while (mLastPongToken.get() == baselineToken) {
                long left = start + timeoutMs - mLink.nowMs();
                if (left <= 0) {
                    return -1L;
                }
                mPongMonitor.wait(left);
            }
        }
        return mLink.nowMs() - start;
    }

    /** Disconnect: drops the network-switch probe and answers a pending any-data probe dead. */
    void cancel() {
        if (mPongProbeTask != null) {
            mPongProbeTask.cancel(true);
            mPongProbeTask = null;
        }
        AnyDataProbe probe = mAnyDataProbe.getAndSet(null);
        if (probe != null) {
            finish(probe, false);
        }
    }
}
