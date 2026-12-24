package se.lublin.mumla.service;

/**
 * Whether Volume- (F4) is held long enough to lock. With the screen off the firmware misses the
 * release and reports every press as a long one a second later, so there the press is timed here.
 * Key reader thread only.
 */
final class LockKeyHold {
    /** Locks when it runs out. */
    interface Timer {
        void start();

        void cancel();
    }

    private final Timer mTimer;
    private boolean mLastSeenDark;

    LockKeyHold(Timer timer) {
        mTimer = timer;
    }

    /** A line of the key itself. */
    void onKeyLine(SleepKeyTracker.Edge edge, boolean interactive) {
        mLastSeenDark = !interactive;
        if (edge == SleepKeyTracker.Edge.DOWN) {
            mTimer.start();
        } else {
            mTimer.cancel();
        }
    }

    /** The firmware reports a long press. */
    boolean isFirmwareLongPressReal() {
        return !mLastSeenDark;
    }

    /** The release would not be seen. */
    void onReaderLost() {
        mTimer.cancel();
    }
}
