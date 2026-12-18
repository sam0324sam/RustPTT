package se.lublin.humla.net;

import java.util.List;

import se.lublin.humla.protobuf.Mumble;

/**
 * Attaches the RustPTT payload (queued fixes and health) to outgoing TCP pings and feeds the
 * server's ack back to the provider. After {@link #MAX_UNACKED_PINGS} consecutive pings that carried
 * fixes without any ack, fixes are no longer attached (health still is) until {@link #reset()}.
 */
public final class RustpttPingAttacher {
    public static final int MAX_FIXES_PER_PING = 50;
    public static final int MAX_UNACKED_PINGS = 3;

    private final RustpttPingPayloadProvider mProvider;
    private int mUnackedPings;

    public RustpttPingAttacher(RustpttPingPayloadProvider provider) {
        mProvider = provider;
    }

    public void attach(Mumble.Ping.Builder b) {
        if (mProvider == null) {
            return;
        }
        boolean suspended;
        synchronized (this) {
            suspended = mUnackedPings >= MAX_UNACKED_PINGS;
        }
        if (!suspended) {
            List<Mumble.RustpttFix> fixes = mProvider.pendingFixes(MAX_FIXES_PER_PING);
            if (fixes != null && !fixes.isEmpty()) {
                b.addAllRustpttFixes(fixes);
                synchronized (this) {
                    mUnackedPings++;
                }
            }
        }
        Mumble.RustpttHealth health = mProvider.health();
        if (health != null) {
            b.setRustpttHealth(health);
        }
    }

    public void onPong(Mumble.Ping pong) {
        if (mProvider == null || pong == null || !pong.hasRustpttFixAck()) {
            return;
        }
        mProvider.onFixAck(pong.getRustpttFixAck());
        synchronized (this) {
            mUnackedPings = 0;
        }
    }

    public synchronized void reset() {
        mUnackedPings = 0;
    }

    public synchronized boolean fixesSuspended() {
        return mUnackedPings >= MAX_UNACKED_PINGS;
    }
}
