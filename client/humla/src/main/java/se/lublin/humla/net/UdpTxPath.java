package se.lublin.humla.net;

/**
 * Picks the path of each TX voice packet: UDP only while UDP is proven fresh, else the TCP
 * tunnel. Pure (the caller passes the clock and the age of the last UDP datagram), so it is
 * tested on the JVM.
 *
 * <p>The rule:
 * <ul>
 *     <li>At each press the caller sends a UDP ping at once. The spurt starts on UDP if a UDP
 *     datagram (pong or voice) arrived within {@link #FRESH_MS}; otherwise on the tunnel.</li>
 *     <li>On the tunnel, the first datagram that arrives after the switch (normally the press
 *     ping's pong) moves the spurt to UDP.</li>
 *     <li>During a spurt, a ping goes out every {@link #PING_INTERVAL_MS} on either path. On UDP,
 *     if no datagram arrived for {@link #STALE_MS}, the spurt moves back to the tunnel; on the
 *     tunnel, the pings' pongs bring it back to UDP once UDP works again.</li>
 * </ul>
 * Switching mid-spurt is safe: the encoder numbers the packets, not the path, so the sequence
 * stays continuous at the receiver.
 *
 * <p>This rule sits on top of {@link TransportController}: it only narrows UDP down. When the
 * controller says voice goes over TCP (forced, Tor, cellular standby idle, UDP blocked, no UDP
 * socket), voice goes over TCP whatever this says.
 *
 * <p>Thread-safe: the record or AAudio control thread asks per packet, the PTT thread presses.
 */
public final class UdpTxPath {
    /** At a press, UDP counts as fresh if a datagram arrived this recently. */
    public static final long FRESH_MS = 5_000L;
    /** On UDP, the spurt falls back to the tunnel after this long without a datagram. */
    public static final long STALE_MS = 2_000L;
    /** A ping goes out this often while the spurt lasts, on either path. */
    public static final long PING_INTERVAL_MS = 1_000L;

    /** What a packet decision changed, for the caller's log. */
    public enum Switch {
        NONE,
        /** Moved to UDP: a datagram arrived while on the tunnel. */
        TO_UDP,
        /** Moved to the tunnel: no datagram for {@link #STALE_MS}. */
        TO_TUNNEL
    }

    private boolean mUdp;
    /** elapsed ms at which the path last went to the tunnel. */
    private long mTunnelSinceMs = Long.MIN_VALUE;
    private boolean mSpurt;
    private long mLastPingMs;
    private Switch mLastSwitch = Switch.NONE;

    /**
     * A press: the spurt starts. The caller sends a UDP ping right after.
     *
     * @param lastRxAgeMs ms since the last UDP datagram, or negative if none arrived
     * @return true when the spurt starts on UDP
     */
    public synchronized boolean onPress(long nowMs, long lastRxAgeMs) {
        mSpurt = true;
        mLastPingMs = nowMs;
        mUdp = lastRxAgeMs >= 0L && lastRxAgeMs <= FRESH_MS;
        if (!mUdp) {
            mTunnelSinceMs = nowMs;
        }
        mLastSwitch = Switch.NONE;
        return mUdp;
    }

    /** Talking started without a press (voice activation); same as a press. */
    public synchronized boolean onTalkStartWithoutPress(long nowMs, long lastRxAgeMs) {
        if (mSpurt) {
            return false;
        }
        onPress(nowMs, lastRxAgeMs);
        return true;
    }

    /** The spurt is over: no more pings. The path holds for any trailing packet. */
    public synchronized void onSpurtEnd() {
        mSpurt = false;
    }

    /**
     * The path for one voice packet.
     *
     * @param lastRxAgeMs ms since the last UDP datagram, or negative if none arrived
     * @return true for UDP, false for the tunnel
     */
    public synchronized boolean useUdp(long nowMs, long lastRxAgeMs) {
        mLastSwitch = Switch.NONE;
        boolean known = lastRxAgeMs >= 0L;
        if (mUdp) {
            if (!known || lastRxAgeMs > STALE_MS) {
                mUdp = false;
                mTunnelSinceMs = nowMs;
                mLastSwitch = Switch.TO_TUNNEL;
            }
        } else if (known && lastRxAgeMs <= STALE_MS && nowMs - lastRxAgeMs > mTunnelSinceMs) {
            mUdp = true;
            mLastSwitch = Switch.TO_UDP;
        }
        return mUdp;
    }

    /** What the last {@link #useUdp} call changed. */
    public synchronized Switch lastSwitch() {
        return mLastSwitch;
    }

    /** True when a ping is due now (during a spurt, on either path); marks it sent. */
    public synchronized boolean pingDue(long nowMs) {
        if (!mSpurt || nowMs - mLastPingMs < PING_INTERVAL_MS) {
            return false;
        }
        mLastPingMs = nowMs;
        return true;
    }

    public synchronized boolean inSpurt() {
        return mSpurt;
    }

    /** A new connection: nothing is known about the new UDP socket. */
    public synchronized void reset() {
        mUdp = false;
        mTunnelSinceMs = Long.MIN_VALUE;
        mSpurt = false;
        mLastPingMs = 0L;
        mLastSwitch = Switch.NONE;
    }
}
