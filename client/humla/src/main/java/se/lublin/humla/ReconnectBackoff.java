package se.lublin.humla;

import java.util.Random;

import se.lublin.humla.util.HumlaException.HumlaDisconnectReason;

/**
 * How long to wait before each reconnect attempt: 3, 6, then every 10 s, and after 10 minutes of
 * failures up to every 60 s, and after an hour every 5 minutes. The first retry after a working connection broke runs within 500 ms.
 * A TLS failure waits 60 s: whatever answered is not a working server, so it rarely helps to hurry.
 * Main thread only.
 */
final class ReconnectBackoff {
    /** Spread over this, so radios dropped together do not all return in the same instant. */
    static final int FAST_RETRY_MAX_MS = 500;
    static final int INITIAL_DELAY_MS = 3_000;
    /**
     * Only a disconnected radio waits this, so a short cap costs a connection attempt every 10 s
     * while the server is away and nothing while connected. When a spot server is reclaimed it
     * drops every radio just before it goes (RustPTT-Server spot.rs), so with this cap each radio
     * is back within about 10 s of the rebuilt server answering.
     */
    static final int MAX_DELAY_MS = 10_000;
    /** An outage this long is no server rebuild: the delay may grow to {@link #LONG_OUTAGE_MAX_DELAY_MS}. */
    static final long LONG_OUTAGE_MS = 10 * 60_000L;
    static final int LONG_OUTAGE_MAX_DELAY_MS = 60_000;
    /** Away this long, the server was shut down: a radio left on need not wake its modem every minute. */
    static final long SHUT_DOWN_MS = 60 * 60_000L;
    static final int SHUT_DOWN_DELAY_MS = 5 * 60_000;
    static final int TLS_FAILURE_DELAY_MS = 60_000;
    /**
     * A connection that breaks sooner than this after login does not start the backoff over, so
     * "connects, then drops at once" slows down like any other failure.
     */
    static final long STABLE_MS = 30_000;

    private static final long NONE = -1;

    private final Random mRandom;
    private int mDelayMs = INITIAL_DELAY_MS;
    private boolean mFastRetryUsed;
    /** When the current connection logged in. */
    private long mSynchronizedAtMs = NONE;
    /** The first failure since the last stable connection. */
    private long mFailingSinceMs = NONE;

    ReconnectBackoff(Random random) {
        mRandom = random;
    }

    /** Starts over: the network came back, the user pressed PTT, or gave up on the connection. */
    void reset() {
        mDelayMs = INITIAL_DELAY_MS;
        mFastRetryUsed = false;
        mSynchronizedAtMs = NONE;
        mFailingSinceMs = NONE;
    }

    void onSynchronized(long nowMs) {
        mSynchronizedAtMs = nowMs;
    }

    /** The connection, or the attempt at one, ended for {@code reason}: the delay before the next. */
    int nextDelayMs(HumlaDisconnectReason reason, long nowMs) {
        boolean wasSynchronized = mSynchronizedAtMs != NONE;
        if (wasSynchronized && nowMs - mSynchronizedAtMs >= STABLE_MS) {
            reset();
        }
        mSynchronizedAtMs = NONE;
        if (mFailingSinceMs == NONE) {
            mFailingSinceMs = nowMs;
        }
        if (!wasSynchronized && nowMs - mFailingSinceMs >= SHUT_DOWN_MS) {
            return SHUT_DOWN_DELAY_MS;
        }
        if (reason == HumlaDisconnectReason.TLS_HANDSHAKE_FAILED) {
            return TLS_FAILURE_DELAY_MS;
        }
        if (wasSynchronized && !mFastRetryUsed && brokeSuddenly(reason)) {
            mFastRetryUsed = true;
            return mRandom.nextInt(FAST_RETRY_MAX_MS + 1);
        }
        int delay = mDelayMs;
        boolean longOutage = nowMs - mFailingSinceMs >= LONG_OUTAGE_MS;
        mDelayMs = Math.min(delay * 2, longOutage ? LONG_OUTAGE_MAX_DELAY_MS : MAX_DELAY_MS);
        return delay;
    }

    private static boolean brokeSuddenly(HumlaDisconnectReason reason) {
        return reason == HumlaDisconnectReason.NETWORK_LOST
                || reason == HumlaDisconnectReason.SOCKET_EOF
                || reason == HumlaDisconnectReason.SOCKET_IO_ERROR;
    }
}
