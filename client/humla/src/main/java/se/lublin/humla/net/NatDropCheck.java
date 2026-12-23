package se.lublin.humla.net;

/**
 * Tells a keepalive interval the carrier NAT did not survive from a short radio loss. Both end the
 * main connection with PING_TIMEOUT within about 20 s of an unanswered ping, but only the first may
 * shorten the learned interval, which costs standby time.
 *
 * <p>A dead NAT flow leaves the network itself working, so the first reconnect logs in at once.
 * Main thread only.
 */
public final class NatDropCheck {
    /** Reconnect delay (3 s) plus the longest login (15 s), rounded up. */
    static final long MAX_RECONNECT_MS = 20_000;

    private String mNetworkKey;
    private int mIntervalS;
    private long mDroppedAtMs;

    /** The main connection got no pongs while idling at {@code intervalS} on {@code networkKey}. */
    public void onPingTimeout(String networkKey, int intervalS, long nowMs) {
        mNetworkKey = networkKey;
        mIntervalS = intervalS;
        mDroppedAtMs = nowMs;
    }

    /** Any other disconnect, including a failed reconnect: the network was down, not the NAT flow. */
    public void clear() {
        mNetworkKey = null;
    }

    /**
     * A connection logged in on {@code networkKey} (null when not in cellular standby).
     *
     * @return the interval that failed, or 0 if the last drop says nothing about the NAT
     */
    public int onSynchronized(String networkKey, long nowMs) {
        boolean natDrop = mNetworkKey != null && mNetworkKey.equals(networkKey)
                && nowMs - mDroppedAtMs <= MAX_RECONNECT_MS;
        mNetworkKey = null;
        return natDrop ? mIntervalS : 0;
    }
}
