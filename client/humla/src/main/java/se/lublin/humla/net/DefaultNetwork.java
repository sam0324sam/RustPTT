package se.lublin.humla.net;

/**
 * The network connections run on, as the system reports it, and when an open connection must be
 * probed because of it. {@code N} is {@code android.net.Network}. Main thread only.
 */
public final class DefaultNetwork<N> {
    /** Null while there is no network, or none was known at the start. */
    private N mCurrent;

    public DefaultNetwork(N current) {
        mCurrent = current;
    }

    /**
     * @return true if an open connection must be probed: it was opened on another network, or
     *         every network was lost since (then it may be dead without either end knowing)
     */
    public boolean onAvailable(N network) {
        boolean probe = !network.equals(mCurrent);
        mCurrent = network;
        return probe;
    }

    /** There is no network at all now. */
    public void onLost() {
        mCurrent = null;
    }
}
