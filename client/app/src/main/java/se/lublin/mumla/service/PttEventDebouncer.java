package se.lublin.mumla.service;

import android.os.SystemClock;

import androidx.annotation.NonNull;

/**
 * Pure-Java PTT event debouncer and dual-path deduplicator.
 *
 * Eliminates duplicate busy tones and race conditions when hardware PTT presses arrive
 * simultaneously via system BroadcastReceiver and the WindowManager logcat bridge.
 */
public final class PttEventDebouncer {
    public static final long DEFAULT_DEDUP_WINDOW_MS = 80L;

    public enum Source {
        BROADCAST,
        LOGCAT,
        UI
    }

    public interface Clock {
        long elapsedRealtime();
    }

    private final Clock mClock;
    private final long mDedupWindowMs;

    private boolean mPressed = false;
    private long mLastDownElapsedMs = -1L;
    private Source mLastDownSource = null;
    private long mLastUpElapsedMs = -1L;
    private Source mLastUpSource = null;
    private long mDedupedCount = 0L;

    public PttEventDebouncer() {
        this(SystemClock::elapsedRealtime, DEFAULT_DEDUP_WINDOW_MS);
    }

    public PttEventDebouncer(@NonNull Clock clock, long dedupWindowMs) {
        mClock = clock;
        mDedupWindowMs = Math.max(0L, dedupWindowMs);
    }

    /**
     * Evaluates whether a PTT DOWN event from {@code source} should be processed.
     *
     * @return true if accepted; false if suppressed as a duplicate or bounce.
     */
    public synchronized boolean shouldAcceptDown(@NonNull Source source) {
        long now = mClock.elapsedRealtime();
        if (mLastDownElapsedMs >= 0L && (now - mLastDownElapsedMs) <= mDedupWindowMs) {
            if (source != mLastDownSource || mPressed) {
                mDedupedCount++;
                return false;
            }
        }
        mPressed = true;
        mLastDownElapsedMs = now;
        mLastDownSource = source;
        return true;
    }

    /**
     * Evaluates whether a PTT UP event from {@code source} should be processed.
     *
     * @return true if accepted; false if suppressed as a duplicate.
     */
    public synchronized boolean shouldAcceptUp(@NonNull Source source) {
        long now = mClock.elapsedRealtime();
        if (mLastUpElapsedMs >= 0L && (now - mLastUpElapsedMs) <= mDedupWindowMs) {
            if (source != mLastUpSource || !mPressed) {
                mDedupedCount++;
                return false;
            }
        }
        mPressed = false;
        mLastUpElapsedMs = now;
        mLastUpSource = source;
        return true;
    }

    /**
     * Clears active pressed state (e.g., after disconnect, TOT cutoff, or floor yield)
     * without erasing recent dedup timestamps so in-flight mirror events are still suppressed.
     */
    public synchronized void clearPressedState() {
        mPressed = false;
    }

    public synchronized boolean isPressed() {
        return mPressed;
    }

    public synchronized long getDedupedCount() {
        return mDedupedCount;
    }
}
