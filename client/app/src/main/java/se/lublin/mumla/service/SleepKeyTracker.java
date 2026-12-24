package se.lublin.mumla.service;

import android.view.KeyEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * Tells presses from releases in WindowManager's log. With the screen off it logs the same line for
 * both, so a line is the release of a key that is held, and else a press. The PTT and Volume- (F4)
 * have a press line of their own as well, and are held only by that one. Key reader thread only.
 */
final class SleepKeyTracker {
    enum Edge { NONE, DOWN, UP }

    /** A line this long after a press is a new press: the release was not seen. */
    private static final long MAX_HOLD_MS = 3000L;
    /** The unlock key is only ever tapped. */
    private static final long MAX_DPAD_HOLD_MS = 1500L;
    /** PTT lines further apart than this belong to different presses. */
    private static final long PTT_TAP_MS = 1_000L;

    /** When each held key was pressed. Not for the PTT. */
    private final Map<Integer, Long> mPressedAtMs = new HashMap<>();
    /** Whether the screen was on at the last line of any key, and of Volume-. */
    private boolean mLastKeyLit;
    private boolean mVolumeDownLit = true;

    private boolean mPttHeld;
    private int mPttKey = -1;
    private int mPttLines; // of mPttKey since the last press or release
    private long mLastPttLineMs;

    static boolean isPttKey(int keyCode) {
        return keyCode == PttKeyPrewarm.PTT_KEYCODE || keyCode == PttKeyPrewarm.PTT_KEYCODE + 1;
    }

    /**
     * @return {@link Edge#NONE} with the screen on: the lock screen then gets the key itself. Only
     *         the release of a Volume- or an unlock key pressed in the dark is still told. Of the
     *         PTT only the release.
     */
    Edge onKeyLine(int keyCode, boolean interactive, long nowMs) {
        mLastKeyLit = interactive;
        if (keyCode == KeyEvent.KEYCODE_F4) {
            mVolumeDownLit = interactive;
        }
        Long pressedAtMs = mPressedAtMs.remove(keyCode);
        if (interactive) {
            mPressedAtMs.clear();
        }
        if (isPttKey(keyCode)) {
            return onPttKeyLine(keyCode, interactive, nowMs);
        }
        if (keyCode == KeyEvent.KEYCODE_F4 || interactive) {
            boolean told = keyCode == KeyEvent.KEYCODE_F4 || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
            return told && pressedAtMs != null ? Edge.UP : Edge.NONE;
        }
        long maxHoldMs = keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? MAX_DPAD_HOLD_MS : MAX_HOLD_MS;
        if (pressedAtMs != null && nowMs - pressedAtMs <= maxHoldMs) {
            return Edge.UP;
        }
        mPressedAtMs.put(keyCode, nowMs);
        return Edge.DOWN;
    }

    private Edge onPttKeyLine(int keyCode, boolean interactive, long nowMs) {
        if (mPttHeld) {
            if (interactive || (mPttKey != -1 && keyCode != mPttKey)) {
                return Edge.NONE; // with the screen on, "ptt.up" follows
            }
            onPttUp();
            return Edge.UP;
        }
        mPttLines = keyCode == mPttKey && nowMs - mLastPttLineMs <= PTT_TAP_MS ? mPttLines + 1 : 1;
        mPttKey = keyCode;
        mLastPttLineMs = nowMs;
        return Edge.NONE;
    }

    /** "ptt.down". {@link Edge#UP} when the key is already up again: its release line came first. */
    Edge onPttDown() {
        if (mPttLines >= 2) {
            onPttUp();
            return Edge.UP;
        }
        mPttHeld = true;
        return Edge.DOWN;
    }

    /** "ptt.up", logged only with the screen on. */
    void onPttUp() {
        mPttHeld = false;
        mPttKey = -1;
        mPttLines = 0;
    }

    /** "p3.down", the press line of Volume-. {@link Edge#NONE} with the screen on, as above. */
    Edge onVolumeDownPressLine(long nowMs) {
        if (mLastKeyLit) {
            return Edge.NONE;
        }
        mVolumeDownLit = false;
        mPressedAtMs.put(KeyEvent.KEYCODE_F4, nowMs);
        return Edge.DOWN;
    }

    /**
     * The firmware reports a long press of Volume-. With the screen off it misses the release and
     * reports every press as a long one.
     *
     * @return whether it is a real one. The screen may be off by its release.
     */
    boolean onVolumeDownLongPressLine(long nowMs) {
        if (mVolumeDownLit) {
            mPressedAtMs.put(KeyEvent.KEYCODE_F4, nowMs);
        }
        return mVolumeDownLit;
    }

    /** No more lines will come. True when the PTT was held: that press must end now. */
    boolean onReaderLost() {
        boolean held = mPttHeld;
        mPressedAtMs.clear();
        onPttUp();
        return held;
    }
}
