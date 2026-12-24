package se.lublin.mumla.service;

/**
 * Keeps the screen dark while the pocket lock is on: with Android's "theater mode" set, no key but
 * the power key wakes the screen. The locked keys then reach the app only through the key log, so
 * it is set only after the log reader proved that it reads, and cleared as soon as it does not.
 * The setting survives a crash and a reboot: {@link TheaterSetting#clear} runs at every app start.
 * Main thread only, except {@link #isOn}.
 */
final class PocketTheater {
    interface Host {
        /** The device may use theater mode (the permission was granted over adb). */
        boolean isAllowed();

        /** Writes the setting; true when it then reads back as written. */
        boolean write(boolean on);

        /** Tests the key log; answered by {@link #onReaderAnswered} or {@link #onReaderSilent}. */
        void checkReader();

        void turnScreenOff();

        /** The system is awake, even if the backlight is not lit yet. */
        boolean isScreenOn();

        /** Calls {@link #onRetryDarken} after {@link #RETRY_MS}. */
        void retryDarken();

        void cancelRetry();
    }

    static final long RETRY_MS = 20;
    /** About a second, when the backlight comes on. After that it is up to the broadcast. */
    private static final int MAX_RETRIES = 50;

    private final Host mHost;
    private boolean mLocked;
    private boolean mChecking;
    /** The screen lit up under the lock and is to go off. */
    private boolean mLitUp;
    private int mRetriesLeft;
    private volatile boolean mOn;

    PocketTheater(Host host) {
        mHost = host;
    }

    void onLocked() {
        mLocked = true;
        check();
    }

    void onUnlocked() {
        mLocked = false;
        mChecking = false;
        mLitUp = false;
        turnOff();
    }

    /**
     * The power key, or the charger, lights the locked screen: turn it off again. But only once the
     * key reader has answered; without it the lit screen is the way out.
     */
    void onScreenOn() {
        mLitUp = mLocked;
        check();
    }

    /**
     * The key reader saw the power key with the screen off. Do not wait for {@link #onScreenOn}: a
     * busy system sends it seconds late, and the backlight comes on after one. The line itself
     * proves that the reader works.
     */
    void onPowerKey() {
        if (mLocked && mOn) {
            stopRetries();
            mRetriesLeft = MAX_RETRIES;
            darken();
        }
    }

    void onRetryDarken() {
        if (mRetriesLeft > 0) {
            mRetriesLeft--;
            darken();
        }
    }

    /** The key line comes just before the system wakes up, and a sleeping system ignores this. */
    private void darken() {
        if (mHost.isScreenOn()) {
            if (!setOn()) {
                stopRetries();
                return;
            }
            mHost.turnScreenOff();
            if (!mHost.isScreenOn()) {
                stopRetries();
                return;
            }
        }
        if (mRetriesLeft > 0) {
            mHost.retryDarken();
        }
    }

    private void stopRetries() {
        mRetriesLeft = 0;
        mHost.cancelRetry();
    }

    /** The power key lights the screen and clears the setting: set it again when it goes dark. */
    void onScreenOff() {
        check();
    }

    /** The key log is read (again). */
    void onReaderStarted() {
        check();
    }

    void onReaderAnswered() {
        mChecking = false;
        if (mLocked && mHost.isAllowed()) {
            if (setOn() && mLitUp) {
                mHost.turnScreenOff();
            }
        }
        mLitUp = false;
    }

    /** No answer in time. */
    void onReaderSilent() {
        if (mChecking) {
            mLitUp = false;
            mChecking = false;
            turnOff();
        }
    }

    void onReaderLost() {
        mLitUp = false;
        turnOff();
    }

    /** The locked screen stays dark: keys must not wake it. */
    boolean isOn() {
        return mOn;
    }

    private void check() {
        if (mLocked && mHost.isAllowed()) {
            mChecking = true;
            mHost.checkReader();
        }
    }

    private boolean setOn() {
        mOn = mHost.write(true);
        if (!mOn) {
            mHost.write(false);
        }
        return mOn;
    }

    private void turnOff() {
        stopRetries();
        if (mOn) {
            mOn = false;
            mHost.write(false);
        }
    }
}
