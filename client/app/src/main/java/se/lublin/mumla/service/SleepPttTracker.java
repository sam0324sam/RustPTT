package se.lublin.mumla.service;

/**
 * Finds the PTT release in WindowManager's log while the screen is off. The firmware logs the key
 * for the press and for the release, but says "ptt.up" only with the screen on. So after a
 * "ptt.down" the next line of that key is the release. Reader thread only.
 */
final class SleepPttTracker {
    /** Key lines further apart than this belong to different presses. */
    private static final long TAP_MS = 1_000L;

    private boolean mPressed;
    private int mKey = -1;
    private int mLines; // of mKey since the last press or release
    private long mLastLineMs;

    static boolean isPttKey(int keyCode) {
        return keyCode == PttKeyPrewarm.PTT_KEYCODE || keyCode == PttKeyPrewarm.PTT_KEYCODE + 1;
    }

    /** A key line. True when it is the release of the held PTT. */
    boolean onKeyLine(int keyCode, boolean interactive, long nowMs) {
        if (!isPttKey(keyCode)) {
            return false;
        }
        if (mPressed) {
            if (interactive || (mKey != -1 && keyCode != mKey)) {
                return false; // with the screen on, "ptt.up" follows
            }
            clear();
            return true;
        }
        mLines = keyCode == mKey && nowMs - mLastLineMs <= TAP_MS ? mLines + 1 : 1;
        mKey = keyCode;
        mLastLineMs = nowMs;
        return false;
    }

    /** "ptt.down". True when the key is already up again: its release line came first. */
    boolean onDown() {
        boolean tapped = mLines >= 2;
        if (tapped) {
            clear();
        } else {
            mPressed = true;
        }
        return tapped;
    }

    /** "ptt.up". */
    void onUp() {
        clear();
    }

    /** No more lines will come. True when a press was held: it must end now. */
    boolean onReaderLost() {
        boolean held = mPressed;
        clear();
        return held;
    }

    private void clear() {
        mPressed = false;
        mKey = -1;
        mLines = 0;
    }
}
