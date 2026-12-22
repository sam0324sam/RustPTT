package se.lublin.humla.net;

/**
 * Learns, per cellular network, how long the carrier NAT keeps an idle TCP flow alive, and from
 * that the keepalive interval the main connection can safely use in TCP standby.
 *
 * <p>Pure logic; {@link KeepaliveTuner} runs the probes and persists {@link #encode()}.
 * Probes climb in {@link #STEP_S} steps from {@link #BASE_S} (or step down below it if even the
 * default fails), and stop once the next step would hit the shortest failure or would no longer
 * raise the main interval. The main interval keeps a margin below the longest confirmed idle and
 * stays below half the server timeout, so two missed pings never trip the server's inactivity
 * timer.
 */
public final class KeepaliveLearner {
    /** Default cellular TCP standby interval, used until probes prove otherwise. */
    public static final int BASE_S = HumlaConnection.PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS;
    public static final int MIN_S = 30;
    static final int STEP_S = 30;
    /** Headroom kept below the server inactivity timeout (= rustptt_wire HEARTBEAT_MARGIN_S). */
    static final int SERVER_MARGIN_S = 30;
    /** A failure is re-tested after this long, in case the carrier relaxed its NAT timer. */
    static final long FAILURE_TTL_MS = 3L * 24 * 60 * 60 * 1000;
    /** Main drops at an interval the probe had confirmed, tolerated before the confirmation is discarded. */
    private static final int MAX_UNEXPLAINED_MAIN_DROPS = 1;

    /** Longest idle the probe survived (0 = none yet). */
    private int mConfirmedS;
    /** Shortest idle that failed (0 = none). */
    private int mFailedS;
    private long mFailedAtMs;
    private int mUnexplainedMainDrops;

    /** Interval for the main connection. {@code serverTimeoutS <= 0} means unknown. */
    public int mainIntervalS(int serverTimeoutS) {
        int value;
        if (mFailedS > 0 && mFailedS <= BASE_S) {
            // Carrier NAT is shorter than the default: stay under what is known to work.
            value = mConfirmedS > 0 ? withMargin(mConfirmedS) : mFailedS / 2;
        } else {
            value = Math.max(BASE_S, withMargin(mConfirmedS));
        }
        value = Math.min(value, serverTimeoutS > 0 ? mainCapS(serverTimeoutS) : BASE_S);
        return Math.max(MIN_S, value);
    }

    /** Next idle duration to probe, or 0 when there is nothing left worth learning. */
    public int nextProbeS(int serverTimeoutS, long nowMs) {
        if (serverTimeoutS <= 0) {
            return 0;
        }
        int failed = mFailedS > 0 && nowMs - mFailedAtMs > FAILURE_TTL_MS ? 0 : mFailedS;
        if (mConfirmedS > 0 && withMargin(mConfirmedS) >= mainCapS(serverTimeoutS)) {
            // A longer idle would no longer raise the main interval.
            return 0;
        }
        int next;
        if (mConfirmedS > 0) {
            next = mConfirmedS + STEP_S;
        } else {
            next = failed == 0 ? BASE_S : failed - STEP_S;
        }
        if (next < MIN_S || next > serverTimeoutS - SERVER_MARGIN_S || (failed > 0 && next >= failed)) {
            return 0;
        }
        return next;
    }

    public void onProbeResult(int idleS, boolean survived, long nowMs) {
        if (survived) {
            mConfirmedS = Math.max(mConfirmedS, idleS);
            if (mFailedS > 0 && mFailedS <= mConfirmedS) {
                mFailedS = 0;
            }
            mUnexplainedMainDrops = 0;
        } else {
            mFailedS = mFailedS == 0 ? idleS : Math.min(mFailedS, idleS);
            mFailedAtMs = nowMs;
            if (mConfirmedS >= mFailedS) {
                // The carrier tightened its NAT timer; earlier confirmations no longer hold.
                mConfirmedS = 0;
            }
        }
    }

    /**
     * The main connection died while idling at {@code intervalS}. Returns true if the learned state
     * changed (the caller should re-apply the main interval).
     */
    public boolean onMainDropped(int intervalS, long nowMs) {
        if (mConfirmedS >= intervalS && mUnexplainedMainDrops < MAX_UNEXPLAINED_MAIN_DROPS) {
            // The probe proved this idle survives, so this is more likely a server restart or radio loss.
            mUnexplainedMainDrops++;
            return false;
        }
        mUnexplainedMainDrops = 0;
        mConfirmedS = 0;
        mFailedS = mFailedS == 0 ? intervalS : Math.min(mFailedS, intervalS);
        mFailedAtMs = nowMs;
        return true;
    }

    static int mainCapS(int serverTimeoutS) {
        return (serverTimeoutS - SERVER_MARGIN_S) / 2;
    }

    private static int withMargin(int confirmedS) {
        int s = confirmedS - Math.max(15, confirmedS / 10);
        return s - Math.floorMod(s, 10);
    }

    public String encode() {
        return mConfirmedS + "," + mFailedS + "," + mFailedAtMs + "," + mUnexplainedMainDrops;
    }

    public static KeepaliveLearner decode(String encoded) {
        KeepaliveLearner l = new KeepaliveLearner();
        if (encoded == null) {
            return l;
        }
        String[] parts = encoded.split(",");
        if (parts.length != 4) {
            return l;
        }
        try {
            l.mConfirmedS = Math.max(0, Integer.parseInt(parts[0]));
            l.mFailedS = Math.max(0, Integer.parseInt(parts[1]));
            l.mFailedAtMs = Long.parseLong(parts[2]);
            l.mUnexplainedMainDrops = Math.max(0, Integer.parseInt(parts[3]));
        } catch (NumberFormatException e) {
            return new KeepaliveLearner();
        }
        return l;
    }

    @Override
    public String toString() {
        return "confirmed=" + mConfirmedS + "s failed=" + mFailedS + "s";
    }
}
