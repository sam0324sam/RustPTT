package se.lublin.mumla.service;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.util.function.LongSupplier;

/**
 * Turns on the pocket lock by itself once the radio has sat in a channel for a while with no key
 * pressed (setting {@code idle_pocket_lock_minutes}, 0 = off). Other people talking does not count
 * as activity. Phones never lock this way.
 *
 * <p>The handler clock stops while the CPU sleeps, so {@link #onScreenOn()} re-checks against
 * the elapsed-realtime clock: a radio that slept past its idle time locks as soon as it wakes.
 */
final class IdlePocketLock {
    private static final String TAG = "IdlePocketLock";
    static final int DEFAULT_MINUTES = 3;

    interface Host {
        boolean isRadio();
        boolean isInChannel();
        boolean isPocketLocked();
        int idleLockMinutes();
        void lock();
    }

    private final BatteryMonitor.Scheduler mScheduler;
    private final Host mHost;
    private final LongSupplier mClock;
    private volatile long mLastActivityMs; // PTT may come off the main thread
    private final Runnable mCheck = this::check;

    IdlePocketLock(Handler handler, Host host) {
        this(BatteryMonitor.Scheduler.on(handler), host, SystemClock::elapsedRealtime);
    }

    IdlePocketLock(BatteryMonitor.Scheduler scheduler, Host host, LongSupplier clock) {
        mScheduler = scheduler;
        mHost = host;
        mClock = clock;
        mLastActivityMs = clock.getAsLong();
    }

    /** A key press, PTT, joining a channel or coming back from the lock: start counting again. */
    void onUserActivity() {
        mLastActivityMs = mClock.getAsLong();
        reschedule();
    }

    /** The conditions (setting, connection, lock state) may have changed: re-arm or disarm. */
    void reschedule() {
        mScheduler.removeCallbacks(mCheck);
        long remaining = remaining();
        if (remaining >= 0) {
            mScheduler.postDelayed(mCheck, remaining);
        }
    }

    /**
     * The app is on screen and bound again. Waking the radio does this too, possibly before
     * {@link #onScreenOn()}: an idle time that has already passed must still lock, not start over.
     */
    void onAppShown() {
        if (remaining() == 0) {
            check();
        } else {
            onUserActivity();
        }
    }

    void onScreenOn() {
        check();
    }

    void stop() {
        mScheduler.removeCallbacks(mCheck);
    }

    private void check() {
        mScheduler.removeCallbacks(mCheck);
        long remaining = remaining();
        if (remaining == 0) {
            Log.i(TAG, "idle " + mHost.idleLockMinutes() + " min in a channel -> pocket lock");
            mHost.lock(); // re-armed by the next activity (unlocking resumes MumlaActivity)
        } else if (remaining > 0) {
            mScheduler.postDelayed(mCheck, remaining);
        }
    }

    private long remaining() {
        return remainingMs(mClock.getAsLong(), mLastActivityMs, mHost.idleLockMinutes(),
                mHost.isRadio(), mHost.isInChannel(), mHost.isPocketLocked());
    }

    /** Milliseconds until the lock is due (0 = now), or -1 when it must not run at all. */
    static long remainingMs(long nowMs, long lastActivityMs, int minutes, boolean radio,
                            boolean inChannel, boolean locked) {
        if (minutes <= 0 || !radio || !inChannel || locked) {
            return -1;
        }
        return Math.max(0, lastActivityMs + minutes * 60_000L - nowMs);
    }

    /** The stored setting; anything unreadable falls back to the default, negatives mean off. */
    static int parseMinutes(String value) {
        if (value == null) {
            return DEFAULT_MINUTES;
        }
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_MINUTES;
        }
    }
}
