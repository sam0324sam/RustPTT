package se.lublin.mumla.app;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.VisibleForTesting;

import java.util.function.LongSupplier;

/**
 * Decoupled key-gesture state machine for {@link PocketLockActivity}.
 *
 * Handles locked-screen hardware key gestures uniformly whether events arrive from
 * {@link PocketLockActivity#dispatchKeyEvent} (screen awake) or from the low-level
 * WindowManager logcat monitor in {@link se.lublin.mumla.service.MumlaService} (screen asleep):
 * - Long-press Volume+ (>= 600ms): announce current time
 * - Double-click Volume+ (<= 550ms): volume +1
 * - Long-press Volume- (>= 600ms): replay the last thing somebody else said
 * - Double-click Volume- (<= 550ms): volume -1
 * - Clean rapid 5x DPAD_DOWN (each gap <= 800ms, reset immediately if any other key is pressed): unlock
 */
public class PocketLockKeyController {
    private static final String TAG = "PocketLockKeyController";

    private static final long VOL_UP_LONG_PRESS_MS = 600L;
    @VisibleForTesting
    static final long VOL_DOWN_LONG_PRESS_MS = 600L;
    private static final long DOUBLE_CLICK_WINDOW_MS = 550L;
    private static final long UNLOCK_CLICK_WINDOW_MS = 800L;
    private static final int UNLOCK_REQUIRED_CLICKS = 5;
    /** A single press may be an accident in the pocket: no sound for it. */
    private static final int AUDIBLE_FROM_CLICKS = 2;
    /** A press inside the window may be handled this much later. */
    private static final long LATE_PRESS_MARGIN_MS = 200L;
    private static final long KEY_BOUNCE_DEBOUNCE_MS = 120L;
    /** Let go this long, the key is not bouncing. In recordings the next press takes 59 ms or more. */
    private static final long MIN_RELEASED_MS = 30L;
    private static final long NOT_RELEASED = Long.MAX_VALUE;
    private static final long LOCK_RESIDUE_GUARD_MS = 600L;

    public interface Callback {
        void onAnnounceTime();
        void onVolumeStep(int delta);
        void onUnlock();

        /** Play the last thing somebody else said. */
        void onReplay();

        /** A press that counts towards unlocking, from the second on. */
        void onUnlockProgress();

        /** The unlock presses stopped short, after at least two. */
        void onUnlockBroken();
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Callback mCallback;
    private final LongSupplier mClock;
    private final long mLockStartElapsedMs;

    private boolean mInitialVolDownReleaseSeen = false;

    private boolean mVolUpPressed = false;
    private boolean mVolUpLongPressFired = false;
    private int mVolUpClickCount = 0;
    private long mLastVolUpClickElapsedMs = 0L;

    /** Volume- is down and may become a long press: a first click, not the end of a double-click. */
    private boolean mVolDownMayHold = false;
    private int mVolDownClickCount = 0;
    private long mLastVolDownClickElapsedMs = 0L;

    private int mUnlockClicks = 0;
    private long mLastUnlockPressUptimeMs = 0L;
    /** When that press was let go, if the key log showed it. */
    private long mUnlockReleaseUptimeMs = NOT_RELEASED;

    private final Runnable mVolDownHeldRunnable = this::onVolumeDownHeld;
    private final Runnable mUnlockTimeoutRunnable = this::onUnlockTimeout;
    private final Runnable mVolUpLongPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mVolUpPressed) return;
            mVolUpLongPressFired = true;
            mVolUpClickCount = 0;
            Log.i(TAG, "Volume+ long-press -> announce time");
            mCallback.onAnnounceTime();
        }
    };

    public PocketLockKeyController(Callback callback) {
        this(callback, SystemClock::elapsedRealtime);
    }

    @VisibleForTesting
    PocketLockKeyController(Callback callback, LongSupplier clock) {
        mCallback = callback;
        mClock = clock;
        mLockStartElapsedMs = clock.getAsLong();
    }

    public synchronized void onVolumeUpEvent(boolean isDown, int repeatCount) {
        resetUnlockStreak("Volume+", true);
        cancelVolumeDown();

        if (isDown) {
            if (repeatCount > 0 || mVolUpPressed) {
                return;
            }
            mVolUpPressed = true;
            mVolUpLongPressFired = false;
            mHandler.removeCallbacks(mVolUpLongPressRunnable);
            mHandler.postDelayed(mVolUpLongPressRunnable, VOL_UP_LONG_PRESS_MS);
            return;
        }

        // Key release
        mHandler.removeCallbacks(mVolUpLongPressRunnable);
        if (!mVolUpPressed) {
            return;
        }
        mVolUpPressed = false;
        if (mVolUpLongPressFired) {
            mVolUpLongPressFired = false;
            return;
        }

        long now = mClock.getAsLong();
        if (now - mLastVolUpClickElapsedMs < KEY_BOUNCE_DEBOUNCE_MS) {
            return;
        }
        if (mVolUpClickCount == 1 && (now - mLastVolUpClickElapsedMs <= DOUBLE_CLICK_WINDOW_MS)) {
            mVolUpClickCount = 0;
            mLastVolUpClickElapsedMs = now;
            Log.i(TAG, "Volume+ double-click -> volume +1");
            mCallback.onVolumeStep(+1);
        } else {
            mVolUpClickCount = 1;
            mLastVolUpClickElapsedMs = now;
        }
    }

    public synchronized void onVolumeDownPress(boolean isRepeat) {
        long now = mClock.getAsLong();
        if (!mInitialVolDownReleaseSeen && (now - mLockStartElapsedMs < LOCK_RESIDUE_GUARD_MS || isRepeat)) {
            return;
        }
        mInitialVolDownReleaseSeen = true;
        if (isRepeat) {
            return;
        }

        resetUnlockStreak("Volume-", true);
        mVolUpClickCount = 0;

        if (now - mLastVolDownClickElapsedMs < KEY_BOUNCE_DEBOUNCE_MS) {
            return;
        }
        if (mVolDownClickCount == 1 && (now - mLastVolDownClickElapsedMs <= DOUBLE_CLICK_WINDOW_MS)) {
            mVolDownClickCount = 0;
            mLastVolDownClickElapsedMs = now;
            Log.i(TAG, "Volume- double-click -> volume -1");
            mCallback.onVolumeStep(-1);
        } else {
            mVolDownClickCount = 1;
            mLastVolDownClickElapsedMs = now;
            mVolDownMayHold = true;
            mHandler.removeCallbacks(mVolDownHeldRunnable);
            mHandler.postDelayed(mVolDownHeldRunnable, VOL_DOWN_LONG_PRESS_MS);
        }
    }

    public synchronized void onVolumeDownRelease() {
        mInitialVolDownReleaseSeen = true;
        endVolumeDownHold();
    }

    /** Runs when Volume- was not released in time. */
    @VisibleForTesting
    synchronized void onVolumeDownHeld() {
        if (!mVolDownMayHold) {
            return;
        }
        cancelVolumeDown();
        Log.i(TAG, "Volume- long-press -> replay");
        mCallback.onReplay();
    }

    private void endVolumeDownHold() {
        mVolDownMayHold = false;
        mHandler.removeCallbacks(mVolDownHeldRunnable);
    }

    /** Neither a double-click nor a long press can follow from the presses so far. */
    private void cancelVolumeDown() {
        endVolumeDownHold();
        mVolDownClickCount = 0;
    }

    /**
     * Counts by when the key was pressed, not by when the press is handled: the main thread can be
     * 100 ms late, which makes the gap to the next press look like a bounce.
     *
     * @param pressUptimeMs when the key was pressed, on the {@link SystemClock#uptimeMillis} clock,
     *                      as in {@link android.view.KeyEvent#getEventTime}
     */
    public synchronized void onDpadDownPress(int repeatCount, long pressUptimeMs) {
        if (repeatCount > 0) {
            return;
        }
        mVolUpClickCount = 0;
        cancelVolumeDown();

        // Negative when the log and the key events deliver out of order.
        long gap = pressUptimeMs - mLastUnlockPressUptimeMs;
        // A first press that wakes the radio is logged late, so the next one can follow in no time.
        boolean wasReleased = mUnlockReleaseUptimeMs != NOT_RELEASED
                && pressUptimeMs - mUnlockReleaseUptimeMs >= MIN_RELEASED_MS;
        if (Math.abs(gap) < KEY_BOUNCE_DEBOUNCE_MS && !wasReleased) {
            if (pressUptimeMs >= mUnlockReleaseUptimeMs) {
                mUnlockReleaseUptimeMs = NOT_RELEASED; // down again
            }
            // The same press. Its earliest time is the true one: the next gap counts from there.
            mLastUnlockPressUptimeMs = Math.min(mLastUnlockPressUptimeMs, pressUptimeMs);
            return;
        }

        mUnlockReleaseUptimeMs = NOT_RELEASED;
        if (mUnlockClicks > 0 && Math.abs(gap) <= UNLOCK_CLICK_WINDOW_MS) {
            mUnlockClicks++;
            mLastUnlockPressUptimeMs = Math.max(mLastUnlockPressUptimeMs, pressUptimeMs);
        } else {
            mUnlockClicks = 1;
            mLastUnlockPressUptimeMs = pressUptimeMs;
        }

        Log.d(TAG, "DPAD_DOWN clean unlock click: " + mUnlockClicks + "/" + UNLOCK_REQUIRED_CLICKS);
        mHandler.removeCallbacks(mUnlockTimeoutRunnable);
        if (mUnlockClicks >= UNLOCK_REQUIRED_CLICKS) {
            mUnlockClicks = 0;
            Log.i(TAG, "Unlocked by 5 clean rapid DPAD_DOWN clicks!");
            mCallback.onUnlock();
        } else {
            mHandler.postDelayed(mUnlockTimeoutRunnable, UNLOCK_CLICK_WINDOW_MS + LATE_PRESS_MARGIN_MS);
            if (mUnlockClicks >= AUDIBLE_FROM_CLICKS) {
                mCallback.onUnlockProgress();
            }
        }
    }

    /**
     * The key log showed the release of the unlock key.
     *
     * @param pressUptimeMs the press it ends, as given to {@link #onDpadDownPress}
     */
    public synchronized void onDpadDownRelease(long pressUptimeMs, long releaseUptimeMs) {
        // Not if the lock screen has got a newer press meanwhile: the log is behind then.
        if (Math.abs(pressUptimeMs - mLastUnlockPressUptimeMs) < KEY_BOUNCE_DEBOUNCE_MS) {
            mUnlockReleaseUptimeMs = releaseUptimeMs;
        }
    }

    public synchronized void onOtherKeyPress(int keyCode) {
        // Silent for the PTT: its own tone follows.
        resetUnlockStreak("keyCode=" + keyCode, keyCode != KeyEvent.KEYCODE_F1 && keyCode != KeyEvent.KEYCODE_F2);
        mVolUpClickCount = 0;
        cancelVolumeDown();
    }

    /** Runs once no press can continue the count any more. */
    @VisibleForTesting
    synchronized void onUnlockTimeout() {
        resetUnlockStreak("timeout", true);
    }

    public synchronized void destroy() {
        mHandler.removeCallbacksAndMessages(null);
        mVolUpPressed = false;
        mVolUpLongPressFired = false;
        mVolUpClickCount = 0;
        cancelVolumeDown();
        mUnlockClicks = 0;
    }

    private void resetUnlockStreak(String reason, boolean audible) {
        mHandler.removeCallbacks(mUnlockTimeoutRunnable);
        if (audible && mUnlockClicks >= AUDIBLE_FROM_CLICKS) {
            mCallback.onUnlockBroken();
        }
        if (mUnlockClicks > 0) {
            Log.d(TAG, "DPAD_DOWN unlock streak reset (" + mUnlockClicks + " -> 0) by " + reason);
            mUnlockClicks = 0;
        }
    }
}
