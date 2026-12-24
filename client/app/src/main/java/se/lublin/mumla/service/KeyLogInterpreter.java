package se.lublin.mumla.service;

import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.NonNull;

import java.util.function.Consumer;

import se.lublin.mumla.service.SleepKeyTracker.Edge;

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

        /** Volume- is down with the screen off: locks when it is held long enough. */
        void startLockTimer();

        void cancelLockTimer();

        void onPowerKeyPress();

        /** A key of the locked radio, for its lock screen. */
        void onLockScreenKey(Consumer<PocketLockState.Screen> key);

        /** {@code SystemClock.uptimeMillis()}, the clock of {@code KeyEvent.getEventTime}. */
        long uptimeMs();
    }

    private final Output mOutput;
    private final SleepKeyTracker mKeys = new SleepKeyTracker();
    private int mSleepKeyLines;
    private long mDpadPressUptimeMs;
    private volatile long mSleepReleaseMs = -LATE_BROADCAST_MS;

    KeyLogInterpreter(@NonNull Output output) {
        mOutput = output;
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
        if (line.contains("unipro.hotkey.ptt.down")) {
            mOutput.onPttDown();
            if (mKeys.onPttDown() == Edge.UP) {
                releaseSeenInLog(nowMs);
            }
        } else if (line.contains("unipro.hotkey.ptt.up")) {
            mKeys.onPttUp();
            mOutput.onPttUp();
        } else if (line.contains("MSG_KEY_F4_LONG_PRESS_TIMEOUT")) {
            if (mKeys.onVolumeDownLongPressLine(nowMs)) {
                mOutput.onPocketLock();
            }
        } else if (line.contains("unipro.hotkey.p3.down")) {
            // Volume- is pressed. Its key line comes just before, but a reader may never get that
            // one: when this line makes logd write out an older one it held back, logd starts
            // reading after the old line, past the key line.
            Edge edge = mKeys.onVolumeDownPressLine(nowMs);
            if (edge == Edge.DOWN) {
                onKey(KeyEvent.KEYCODE_F4, edge, false, nowMs);
            }
        } else if (line.contains("interceptKeyTq keycode=")) {
            int keyCode = HardwareKeyBridge.parseInterceptKeyCode(line);
            boolean interactive = !line.contains("interactive=false");
            if (!interactive) {
                // logd holds back a line that repeats the one before, and with the screen off a key's
                // lines are all the same: 5 quick presses would arrive as 2. Our line comes between.
                mOutput.writeLogLine("Key " + keyCode + " with the screen off, line " + ++mSleepKeyLines);
            }
            onKey(keyCode, mKeys.onKeyLine(keyCode, interactive, nowMs), interactive, nowMs);
        }
    }

    /** No more lines come, and so no release either. */
    void onReaderLost() {
        if (mKeys.onReaderLost()) {
            Log.w("KeyLogInterpreter", "Key log lost during a PTT press: ending it");
            mOutput.onPttUp();
        }
        mOutput.cancelLockTimer();
    }

    private void onKey(int keyCode, Edge edge, boolean interactive, long nowMs) {
        if (SleepKeyTracker.isPttKey(keyCode)) {
            if (!interactive) {
                mOutput.keepAwake();
            }
            if (edge == Edge.UP) {
                releaseSeenInLog(nowMs);
            }
        } else if (keyCode == KeyEvent.KEYCODE_F4) {
            if (edge == Edge.DOWN) {
                mOutput.startLockTimer();
            } else {
                mOutput.cancelLockTimer();
            }
        }
        if ((interactive && edge == Edge.NONE) || !mOutput.isPocketLocked()) {
            return;
        }
        mOutput.keepAwake();
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                mOutput.onLockScreenKey(screen -> screen.onVolumeUpEvent(edge == Edge.DOWN));
                break;
            case KeyEvent.KEYCODE_F4:
                if (edge == Edge.DOWN) {
                    mOutput.onLockScreenKey(PocketLockState.Screen::onVolumeDownPress);
                } else if (edge == Edge.UP) {
                    mOutput.onLockScreenKey(PocketLockState.Screen::onVolumeDownRelease);
                }
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                long uptimeMs = mOutput.uptimeMs();
                if (edge == Edge.DOWN) {
                    mDpadPressUptimeMs = uptimeMs;
                    mOutput.onLockScreenKey(screen -> screen.onDpadDownPress(uptimeMs));
                } else {
                    long pressUptimeMs = mDpadPressUptimeMs;
                    mOutput.onLockScreenKey(screen -> screen.onDpadDownRelease(pressUptimeMs, uptimeMs));
                }
                break;
            case KeyEvent.KEYCODE_POWER:
                if (edge == Edge.DOWN) {
                    mOutput.onPowerKeyPress();
                }
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: // the firmware's own, after F4
                break;
            default:
                if (keyCode > 0) {
                    mOutput.onLockScreenKey(screen -> screen.onOtherKeyPress(keyCode));
                }
                break;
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
