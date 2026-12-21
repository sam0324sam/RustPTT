package se.lublin.humla.net;

import android.util.Log;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Learns the longest safe cellular TCP-standby keepalive interval for each carrier, without ever
 * risking the main connection: a separate {@link KeepaliveProbe} connection idles for increasing
 * durations, and each check is compared against a ping on the main connection sent at the same
 * moment. Probe silent while main answers = the probe's NAT entry expired; both silent = bad
 * network, sample discarded.
 *
 * <p>Learned state is kept per network key (carrier MCC-MNC, roaming separately) through
 * {@link Store}; the server's inactivity timeout, reported in probe replies, is kept per server.
 */
public final class KeepaliveTuner {
    private static final String TAG = "KeepaliveTuner";
    private static final int PROBE_REPLY_TIMEOUT_MS = 10_000;
    private static final long OPEN_RETRY_DELAY_MS = 60_000L;
    private static final int MAX_OPEN_FAILURES = 3;
    private static final String NETWORK_PREFIX = "net:";
    private static final String SERVER_TIMEOUT_PREFIX = "timeout:";

    public interface Store {
        String load(String key);

        void save(String key, String value);
    }

    public interface Listener {
        /** The main interval for the current network may have changed. Called on the tuner thread. */
        void onMainIntervalChanged();
    }

    private final Store mStore;
    private final Listener mListener;
    private final ExecutorService mControlPingExecutor = Executors.newSingleThreadExecutor();

    private Thread mThread;
    private HumlaConnection mConnection;
    private String mNetworkKey;
    private String mServerKey;

    public KeepaliveTuner(Store store, Listener listener) {
        mStore = store;
        mListener = listener;
    }

    /** Interval the main connection should use in cellular TCP standby on {@code networkKey}. */
    public synchronized int mainIntervalS(String networkKey, String serverKey) {
        return loadLearner(networkKey).mainIntervalS(loadServerTimeoutS(serverKey));
    }

    /**
     * Starts learning for this connection and network. Learning runs at most once per
     * (connection, network, server); repeated calls, e.g. from frequent network callbacks, are no-ops.
     */
    public synchronized void start(HumlaConnection connection, String networkKey, String serverKey) {
        if (mThread != null && mConnection == connection
                && networkKey.equals(mNetworkKey) && serverKey.equals(mServerKey)) {
            return;
        }
        stop();
        mConnection = connection;
        mNetworkKey = networkKey;
        mServerKey = serverKey;
        final Thread thread = new Thread(() -> run(connection, networkKey, serverKey), "KeepaliveTuner");
        thread.setDaemon(true);
        mThread = thread;
        thread.start();
    }

    public synchronized void stop() {
        if (mThread != null) {
            mThread.interrupt();
            mThread = null;
        }
        mConnection = null;
        mNetworkKey = null;
        mServerKey = null;
    }

    /**
     * The main connection timed out (no pongs) while idling at {@code intervalS} in TCP standby.
     *
     * @return true if the learned interval changed.
     */
    public synchronized boolean onMainDropped(String networkKey, int intervalS) {
        KeepaliveLearner learner = loadLearner(networkKey);
        boolean changed = learner.onMainDropped(intervalS, System.currentTimeMillis());
        mStore.save(NETWORK_PREFIX + networkKey, learner.encode());
        KeepaliveLog.event("LEARN main dropped at " + intervalS + "s on " + networkKey
                + (changed ? " -> " + learner : " (ignored once, probe had confirmed it)"));
        return changed;
    }

    private void run(HumlaConnection conn, String networkKey, String serverKey) {
        KeepaliveProbe probe = null;
        int openFailures = 0;
        try {
            // Always open the probe once, even when this network looks fully learned: its reply carries
            // the server's current timeout, and a server that raised it (600 -> 900 s) lifts the cap.
            // The probe opens right after the main connection, while the modem is awake anyway; if
            // nothing is left to learn the loop below logs "LEARN done" and closes it at once.
            while (!Thread.currentThread().isInterrupted()) {
                if (probe == null) {
                    try {
                        probe = conn.openKeepaliveProbe(PROBE_REPLY_TIMEOUT_MS);
                    } catch (IOException e) {
                        openFailures++;
                        KeepaliveLog.event("LEARN probe open failed (" + openFailures + "): " + e.getMessage());
                        if (openFailures >= MAX_OPEN_FAILURES) {
                            return;
                        }
                        Thread.sleep(OPEN_RETRY_DELAY_MS);
                        continue;
                    }
                    if (probe == null) {
                        KeepaliveLog.event("LEARN disabled: server does not answer keepalive probes");
                        return;
                    }
                    openFailures = 0;
                    if (saveServerTimeoutS(serverKey, probe.getServerTimeoutS())) {
                        mListener.onMainIntervalChanged();
                    }
                }

                int serverTimeoutS = probe.getServerTimeoutS();
                KeepaliveLearner learner = synchronizedLoad(networkKey);
                int idleS = learner.nextProbeS(serverTimeoutS, System.currentTimeMillis());
                if (idleS == 0) {
                    KeepaliveLog.event("LEARN done on " + networkKey + ": " + learner
                            + " main=" + learner.mainIntervalS(serverTimeoutS) + "s server=" + serverTimeoutS + "s");
                    return;
                }
                KeepaliveLog.event("LEARN probing idle=" + idleS + "s on " + networkKey);
                Thread.sleep(idleS * 1000L);

                // Control sample on the main connection, sent at the same moment as the probe ping.
                Future<Long> mainRtt = mControlPingExecutor.submit(
                        () -> conn.pingMainAndAwaitPong(PROBE_REPLY_TIMEOUT_MS));
                boolean survived;
                String detail;
                try {
                    detail = "probe rtt=" + probe.ping(PROBE_REPLY_TIMEOUT_MS) + "ms";
                    survived = true;
                } catch (IOException e) {
                    detail = "probe failed: " + e.getClass().getSimpleName() + " " + e.getMessage();
                    survived = false;
                }
                long mainRttMs = awaitQuietly(mainRtt);
                detail += " main rtt=" + mainRttMs + "ms";

                if (!survived) {
                    probe.close();
                    probe = null;
                }
                if (!survived && mainRttMs < 0) {
                    KeepaliveLog.event("LEARN idle=" + idleS + "s inconclusive (" + detail + ")");
                    continue;
                }
                synchronized (this) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    KeepaliveLearner current = loadLearner(networkKey);
                    current.onProbeResult(idleS, survived, System.currentTimeMillis());
                    mStore.save(NETWORK_PREFIX + networkKey, current.encode());
                    KeepaliveLog.event("LEARN idle=" + idleS + "s " + (survived ? "OK" : "FAILED")
                            + " (" + detail + ") -> " + current
                            + " main=" + current.mainIntervalS(serverTimeoutS) + "s");
                }
                mListener.onMainIntervalChanged();
            }
        } catch (InterruptedException e) {
            // stop() or a network change.
        } catch (RuntimeException e) {
            Log.w(TAG, "keepalive tuner crashed", e);
            KeepaliveLog.event("LEARN error: " + e);
        } finally {
            if (probe != null) {
                probe.close();
            }
        }
    }

    private static long awaitQuietly(Future<Long> future) throws InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException e) {
            return -1L;
        }
    }

    private synchronized KeepaliveLearner synchronizedLoad(String networkKey) {
        return loadLearner(networkKey);
    }

    private KeepaliveLearner loadLearner(String networkKey) {
        return KeepaliveLearner.decode(mStore.load(NETWORK_PREFIX + networkKey));
    }

    private int loadServerTimeoutS(String serverKey) {
        try {
            String value = mStore.load(SERVER_TIMEOUT_PREFIX + serverKey);
            return value == null ? 0 : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Returns true if the stored value changed. */
    private synchronized boolean saveServerTimeoutS(String serverKey, int timeoutS) {
        if (loadServerTimeoutS(serverKey) == timeoutS) {
            return false;
        }
        mStore.save(SERVER_TIMEOUT_PREFIX + serverKey, Integer.toString(timeoutS));
        KeepaliveLog.event("LEARN server " + serverKey + " timeout=" + timeoutS + "s");
        return true;
    }
}
