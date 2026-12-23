package se.lublin.mumla.service;

/**
 * Whether the connection windows (error, connecting) still have something to tell the user.
 * Main thread only.
 */
final class OutageNotice {
    private boolean mErrorShown;
    private boolean mAcknowledged;

    /** @param retry an automatic retry of the same outage, not a connect by hand */
    void onAttempt(boolean retry) {
        mErrorShown = false;
        if (!retry) {
            mAcknowledged = false;
        }
    }

    void onConnected() {
        mAcknowledged = false;
    }

    /** The reconnect ended without a connection: kicked, refused, cancelled or disconnected. */
    void onStopped() {
        mAcknowledged = false;
    }

    /** This one error was seen. */
    void markErrorShown() {
        mErrorShown = true;
    }

    /** The user closed the window and leaves the reconnect running: silent until it ends. */
    void acknowledge() {
        mErrorShown = true;
        mAcknowledged = true;
    }

    boolean isAcknowledged() {
        return mAcknowledged;
    }

    boolean isErrorShown(boolean reconnecting) {
        return mErrorShown || (mAcknowledged && reconnecting);
    }
}
