package se.lublin.humla.model;

/**
 * Immutable snapshot of core network, cryptographic, and audio pipeline metrics.
 * Hot paths update lock-free counters; snapshots are constructed on demand.
 */
public final class HumlaCoreMetrics {
    public static final HumlaCoreMetrics EMPTY = new HumlaCoreMetrics();

    public final long tcpRttUs;
    public final long tcpRttAvgUs;
    public final long udpRttUs;
    public final long udpRttAvgUs;
    public final boolean usingUdp;
    public final long udpFallbackCount;
    public final long pingTimeoutCount;
    public final long rxGood;
    public final long rxLate;
    public final long rxLost;
    public final long rxResync;
    public final long rxDecryptErrors;
    public final long txRemoteGood;
    public final long txRemoteLate;
    public final long txRemoteLost;
    public final long audioInputReadErrors;
    public final long audioTrackUnderrunCount;
    public final long audioTrackWriteErrors;
    public final long opusEncodeAvgUs;
    public final long opusDecodeAvgUs;
    public final long jitterMissingFrames;

    public HumlaCoreMetrics() {
        this(0L, 0L, 0L, 0L, false, 0L, 0L,
                0L, 0L, 0L, 0L, 0L,
                0L, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 0L);
    }

    public HumlaCoreMetrics(
            long tcpRttUs,
            long tcpRttAvgUs,
            long udpRttUs,
            long udpRttAvgUs,
            boolean usingUdp,
            long udpFallbackCount,
            long pingTimeoutCount,
            long rxGood,
            long rxLate,
            long rxLost,
            long rxResync,
            long rxDecryptErrors,
            long txRemoteGood,
            long txRemoteLate,
            long txRemoteLost,
            long audioInputReadErrors,
            long audioTrackUnderrunCount,
            long audioTrackWriteErrors,
            long opusEncodeAvgUs,
            long opusDecodeAvgUs,
            long jitterMissingFrames) {
        this.tcpRttUs = tcpRttUs;
        this.tcpRttAvgUs = tcpRttAvgUs;
        this.udpRttUs = udpRttUs;
        this.udpRttAvgUs = udpRttAvgUs;
        this.usingUdp = usingUdp;
        this.udpFallbackCount = udpFallbackCount;
        this.pingTimeoutCount = pingTimeoutCount;
        this.rxGood = rxGood;
        this.rxLate = rxLate;
        this.rxLost = rxLost;
        this.rxResync = rxResync;
        this.rxDecryptErrors = rxDecryptErrors;
        this.txRemoteGood = txRemoteGood;
        this.txRemoteLate = txRemoteLate;
        this.txRemoteLost = txRemoteLost;
        this.audioInputReadErrors = audioInputReadErrors;
        this.audioTrackUnderrunCount = audioTrackUnderrunCount;
        this.audioTrackWriteErrors = audioTrackWriteErrors;
        this.opusEncodeAvgUs = opusEncodeAvgUs;
        this.opusDecodeAvgUs = opusDecodeAvgUs;
        this.jitterMissingFrames = jitterMissingFrames;
    }

    @Override
    public String toString() {
        return "HumlaCoreMetrics{"
                + "tcpRttUs=" + tcpRttUs
                + ", tcpRttAvgUs=" + tcpRttAvgUs
                + ", udpRttUs=" + udpRttUs
                + ", udpRttAvgUs=" + udpRttAvgUs
                + ", usingUdp=" + usingUdp
                + ", udpFallbackCount=" + udpFallbackCount
                + ", pingTimeoutCount=" + pingTimeoutCount
                + ", rxGood=" + rxGood
                + ", rxLate=" + rxLate
                + ", rxLost=" + rxLost
                + ", rxResync=" + rxResync
                + ", rxDecryptErrors=" + rxDecryptErrors
                + ", txRemoteGood=" + txRemoteGood
                + ", txRemoteLate=" + txRemoteLate
                + ", txRemoteLost=" + txRemoteLost
                + ", audioInputReadErrors=" + audioInputReadErrors
                + ", audioTrackUnderrunCount=" + audioTrackUnderrunCount
                + ", audioTrackWriteErrors=" + audioTrackWriteErrors
                + ", opusEncodeAvgUs=" + opusEncodeAvgUs
                + ", opusDecodeAvgUs=" + opusDecodeAvgUs
                + ", jitterMissingFrames=" + jitterMissingFrames
                + '}';
    }
}
