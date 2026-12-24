package se.lublin.mumla.service;

import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.NonNull;

/**
 * Turns WindowManager's log lines into key actions, one line at a time. Reads no log and starts no
 * timer itself, so that recorded logs can be played through it. Key reader thread only, unless
 * noted.
 */
final class KeyLogInterpreter {
    /** Our own line under the tag we read: seeing it proves that the key lines come through too. */
    static final String CHECK_LINE = "Mumla key reader check";
    /** A vendor broadcast this soon after a release seen in the log is a late copy of that press. */
    private static final long LATE_BROADCAST_MS = 1_000L;

    interface Output {
        void onReaderAnswered();

        /** See {@link HardwareKeyBridge.Callback#onPttKeyLine}. */
        void onPttKeyLine();

        void onPttDown();

        void onPttUp();

        /** The firmware reports a long press of the lock key, and it is a real one. */
        void onPocketLock();

        boolean isPocketLocked();

        /** Another key may follow while the screen stays off. */
        void keepAwake();

        /** Writes a line to the main and system logs, between two that would otherwise be the same. */
        void writeLogLine(String line);

        // Keys of the locked radio while the screen is off.

        void onVolumeDownPress();

        void onVolumeDownRelease();

        void onVolumeUpEvent(boolean isDown);

        void onDpadDownPress();

        /** Follows each {@link #onDpadDownPress}, also if the screen came on in between. */
        void onDpadDownRelease();

        void onPowerKeyPress();

        void onOtherKeyPress(int keyCode);
    }

    private final Output mOutput;
    private final LockKeyHold mLockKeyHold;
    private final SleepPttTracker mPttTracker = new SleepPttTracker();
    private SleepKeyTracker mSleepKeys = new SleepKeyTracker();
    private int mSleepKeyLines;
    private boolean mLastKeyLit;
    private volatile long mSleepReleaseMs = -LATE_BROADCAST_MS;

    KeyLogInterpreter(@NonNull Output output, @NonNull LockKeyHold.Timer lockTimer) {
        mOutput = output;
        mLockKeyHold = new LockKeyHold(lockTimer);
    }

    void onReaderStarted() {
        mSleepKeys = new SleepKeyTracker();
    }

    /** @param nowMs when the line was read, in {@code SystemClock.elapsedRealtime()} */
    void onLine(@NonNull String line, long nowMs) {
        if (line.contains(CHECK_LINE)) {
            mOutput.onReaderAnswered();
            return;
        }
        if (PttKeyPrewarm.isPttKeyLine(line)) {
            // Not exclusive: the same line still feeds the checks below.
            mOutput.onPttKeyLine();
        }
        trackSleepRelease(line, nowMs);
        if (line.contains("unipro.hotkey.ptt.down")) {
            mOutput.onPttDown();
            if (mPttTracker.onDown()) {
                releaseSeenInLog(nowMs);
            }
        } else if (line.contains("unipro.hotkey.ptt.up")) {
            mPttTracker.onUp();
            mOutput.onPttUp();
        } else if (line.contains("MSG_KEY_F4_LONG_PRESS_TIMEOUT")) {
            if (mLockKeyHold.isFirmwareLongPressReal()) {
                mSleepKeys.onHeld(KeyEvent.KEYCODE_F4, nowMs);
                mOutput.onPocketLock();
            }
        } else if (line.contains("interceptKeyTq keycode=")) {
            int keyCode = HardwareKeyBridge.parseInterceptKeyCode(line);
            boolean interactive = !line.contains("interactive=false");
            mLastKeyLit = interactive;
            if (interactive && keyCode == KeyEvent.KEYCODE_DPAD_DOWN && mSleepKeys.isHeld(keyCode)
                    && mOutput.isPocketLocked()) {
                mOutput.onDpadDownRelease();
            }
            SleepKeyTracker.Edge edge = mSleepKeys.onKeyLine(keyCode, interactive, nowMs);
            if (keyCode == KeyEvent.KEYCODE_F4) {
                mLockKeyHold.onKeyLine(edge, interactive);
            }
            onSleepKeyEdge(keyCode, edge);
        } else if (line.contains("unipro.hotkey.p3.down") && !mLastKeyLit) {
            // Volume- is pressed. Its key line comes just before, but a reader may never get that
            // one: when this line makes logd write out an older one it held back, logd starts
            // reading after the old line, past the key line.
            mSleepKeys.onHeld(KeyEvent.KEYCODE_F4, nowMs);
            mLockKeyHold.onKeyLine(SleepKeyTracker.Edge.DOWN, false);
            onSleepKeyEdge(KeyEvent.KEYCODE_F4, SleepKeyTracker.Edge.DOWN);
        }
    }

    private void onSleepKeyEdge(int keyCode, SleepKeyTracker.Edge edge) {
        if (edge != SleepKeyTracker.Edge.NONE && mOutput.isPocketLocked()) {
            mOutput.keepAwake();
            onPocketSleepKey(keyCode, edge == SleepKeyTracker.Edge.DOWN);
        }
    }

    /** No more lines come, and so no release either. */
    void onReaderLost() {
        if (mPttTracker.onReaderLost()) {
            Log.w("KeyLogInterpreter", "Key log lost during a PTT press: ending it");
            mOutput.onPttUp();
        }
        mLockKeyHold.onReaderLost();
    }

    /** A key of the locked radio while the screen is off. */
    private void onPocketSleepKey(int keyCode, boolean isDown) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                mOutput.onVolumeUpEvent(isDown);
                break;
            case KeyEvent.KEYCODE_F4:
                if (isDown) {
                    mOutput.onVolumeDownPress();
                } else {
                    mOutput.onVolumeDownRelease();
                }
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (isDown) {
                    mOutput.onDpadDownPress();
                } else {
                    mOutput.onDpadDownRelease();
                }
                break;
            case KeyEvent.KEYCODE_POWER:
                if (isDown) {
                    mOutput.onPowerKeyPress();
                }
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: // the firmware's own, after F4
                break;
            default:
                if (keyCode > 0) {
                    mOutput.onOtherKeyPress(keyCode);
                }
                break;
        }
    }

    /** Ends the press at its release line: with the screen off no "ptt.up" follows. */
    private void trackSleepRelease(String line, long nowMs) {
        if (!line.contains("interceptKeyTq keycode=")) {
            return;
        }
        int keyCode = HardwareKeyBridge.parseInterceptKeyCode(line);
        boolean interactive = !line.contains("interactive=false");
        if (!interactive) {
            // logd holds back a line that repeats the one before, and with the screen off a key's
            // lines are all the same: 5 quick presses would arrive as 2. Our line comes between.
            mOutput.writeLogLine("Key " + keyCode + " with the screen off, line " + ++mSleepKeyLines);
        }
        if (!interactive && SleepPttTracker.isPttKey(keyCode)) {
            mOutput.keepAwake();
        }
        if (mPttTracker.onKeyLine(keyCode, interactive, nowMs)) {
            releaseSeenInLog(nowMs);
        }
    }

    private void releaseSeenInLog(long nowMs) {
        mSleepReleaseMs = nowMs;
        mOutput.onPttUp();
    }

    /** See {@link HardwareKeyBridge#isLateBroadcast}. Any thread. */
    boolean isLateBroadcast(long nowMs) {
        return nowMs - mSleepReleaseMs < LATE_BROADCAST_MS;
    }
}
