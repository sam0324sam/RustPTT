package se.lublin.mumla.map;

import java.util.function.LongSupplier;

import se.lublin.humla.protobuf.Mumble;

/**
 * Subscribes to member locations while the map is on screen, and sends locate-now with a cooldown.
 * Subscription follows visibility and connection: it is re-sent after every reconnect while visible.
 */
public final class LocationSubscription {
    public static final long LOCATE_COOLDOWN_MS = 60_000;

    public interface Sender {
        /** Sends a message; false when there is no synchronized connection. */
        boolean send(Mumble.RustpttLocation m);
    }

    private final Sender sender;
    private final LongSupplier clockMs;
    private boolean visible;
    private boolean connected;
    private boolean subscribed;
    private boolean everLocated;
    private long lastLocateMs;

    public LocationSubscription(Sender sender, LongSupplier clockMs) {
        this.sender = sender;
        this.clockMs = clockMs;
    }

    public synchronized void setVisible(boolean visible) {
        this.visible = visible;
        if (visible && connected && !subscribed) {
            subscribe();
        } else if (!visible && subscribed) {
            subscribed = false;
            if (connected) {
                send(Mumble.RustpttLocation.Kind.UNSUBSCRIBE);
            }
        }
    }

    public synchronized void onConnected() {
        connected = true;
        subscribed = false;
        if (visible) {
            subscribe();
        }
    }

    public synchronized void onDisconnected() {
        connected = false;
        subscribed = false;
    }

    public synchronized boolean isConnected() {
        return connected;
    }

    public synchronized boolean locateNow() {
        if (!connected || cooldownRemainingMs() > 0) {
            return false;
        }
        if (!send(Mumble.RustpttLocation.Kind.LOCATE_NOW)) {
            return false;
        }
        everLocated = true;
        lastLocateMs = clockMs.getAsLong();
        return true;
    }

    public synchronized long cooldownRemainingMs() {
        if (!everLocated) {
            return 0;
        }
        long remaining = LOCATE_COOLDOWN_MS - (clockMs.getAsLong() - lastLocateMs);
        return Math.min(LOCATE_COOLDOWN_MS, Math.max(0, remaining));
    }

    private void subscribe() {
        subscribed = send(Mumble.RustpttLocation.Kind.SUBSCRIBE);
    }

    private boolean send(Mumble.RustpttLocation.Kind kind) {
        Mumble.RustpttLocation.Builder b = Mumble.RustpttLocation.newBuilder().setKind(kind);
        if (kind == Mumble.RustpttLocation.Kind.SUBSCRIBE) {
            b.setSinceMs(0);
        }
        return sender.send(b.build());
    }
}
