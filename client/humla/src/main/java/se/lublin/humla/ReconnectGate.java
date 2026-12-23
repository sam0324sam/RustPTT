package se.lublin.humla;

/**
 * Who may start the next connection attempt: the backoff, or, once the user cancelled the
 * reconnect, a PTT press. A kick, a refused login and a disconnect by hand are no pause: a press
 * does not revive those (two devices with one name would take turns kicking each other).
 * Main thread only.
 */
final class ReconnectGate {
    /** What a PTT press does about the connection. */
    enum Press {
        /** Nothing is waiting, and nothing may be revived. */
        NONE,
        /** Skip the rest of the backoff. */
        RETRY_NOW,
        /** Connected, as far as we know: ask the server, and reconnect at once if it is gone. */
        CHECK_LINK,
        /** Connecting: should that fail, retry at once. */
        RETRY_AFTER_ATTEMPT,
        /** The user had cancelled the reconnect: start it again. */
        RESUME
    }

    private boolean mRetry;
    private boolean mPaused;

    /** @param retry the backoff or a press started it, not the user picking a server */
    void onAttempt(boolean retry) {
        mRetry = retry;
        mPaused = false;
    }

    /** "Cancel reconnect". Counts only if a reconnect was waiting or a retry is under way. */
    void onCancelled(boolean reconnecting, ConnectionState state) {
        if (reconnecting || isRetryAttempt(state)) {
            mPaused = true;
        }
    }

    /** Disconnected by hand, kicked or refused. */
    void onStopped() {
        mPaused = false;
    }

    boolean isPaused() {
        return mPaused;
    }

    /** The attempt under way is a retry. */
    boolean isRetryAttempt(ConnectionState state) {
        return mRetry && state == ConnectionState.CONNECTING;
    }

    Press onPress(boolean autoReconnect, boolean reconnecting, ConnectionState state) {
        if (!autoReconnect) {
            return Press.NONE;
        }
        if (mPaused && state != ConnectionState.CONNECTED) {
            return Press.RESUME;
        }
        if (state == ConnectionState.CONNECTED) {
            return Press.CHECK_LINK;
        }
        if (state == ConnectionState.CONNECTING) {
            return Press.RETRY_AFTER_ATTEMPT;
        }
        return reconnecting ? Press.RETRY_NOW : Press.NONE;
    }
}
