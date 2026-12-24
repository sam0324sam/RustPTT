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
    }

    private final Host mHost;
    private boolean mLocked;
    private boolean mChecking;
    /** The screen lit up under the lock and is to go off. */
    private boolean mLitUp;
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
            mOn = mHost.write(true);
            if (!mOn) {
                mHost.write(false);
            } else if (mLitUp) {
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

    private void turnOff() {
        if (mOn) {
            mOn = false;
            mHost.write(false);
        }
    }
}
