package se.lublin.mumla.service;

import android.view.KeyEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * Tells presses from releases while the screen is off: the system then logs the same line for both.
 * Not for the PTT, see {@link SleepPttTracker}. Key reader thread only.
 */
final class SleepKeyTracker {
    enum Edge { NONE, DOWN, UP }

    /** A line this long after a press is a new press: the release was not seen. */
    private static final long MAX_HOLD_MS = 3000L;
    /** The unlock key is only ever tapped. */
    private static final long MAX_DPAD_HOLD_MS = 1500L;
    /** Volume- is held on purpose, to lock or to replay. Its release taken for a press would replay. */
    private static final long MAX_VOLUME_DOWN_HOLD_MS = 10_000L;
    private static final int VOLUME_DOWN = KeyEvent.KEYCODE_F4;

    /** When each held key was pressed. */
    private final Map<Integer, Long> mPressedAtMs = new HashMap<>();

    /**
     * @return {@link Edge#NONE} with the screen on: the lock screen then gets the key itself. Only
     *         the release of a Volume- pressed in the dark is still told.
     */
    Edge onKeyLine(int keyCode, boolean interactive, long nowMs) {
        if (interactive) {
            boolean released = keyCode == VOLUME_DOWN && mPressedAtMs.containsKey(VOLUME_DOWN);
            mPressedAtMs.clear();
            return released ? Edge.UP : Edge.NONE;
        }
        Long pressedAtMs = mPressedAtMs.remove(keyCode);
        long maxHoldMs = keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? MAX_DPAD_HOLD_MS
                : keyCode == VOLUME_DOWN ? MAX_VOLUME_DOWN_HOLD_MS : MAX_HOLD_MS;
        if (pressedAtMs != null && nowMs - pressedAtMs <= maxHoldMs) {
            return Edge.UP;
        }
        mPressedAtMs.put(keyCode, nowMs);
        return Edge.DOWN;
    }

    /** The key is down now, pressed with the screen on. The screen may be off by its release. */
    void onHeld(int keyCode, long nowMs) {
        mPressedAtMs.put(keyCode, nowMs);
    }

    /** Pressed with the screen off and not released since. */
    boolean isHeld(int keyCode) {
        return mPressedAtMs.containsKey(keyCode);
    }
}
