package se.lublin.humla.audio;

/**
 * The "conversation warm window": after conversation activity the mic keeps capturing (every
 * frame discarded) for {@link #WINDOW_MS}, so a reply press needs no mic start. On the G393 a
 * mic start costs ~95 ms behind the speaker HAL and invalidates every output track (record /
 * playback concurrency), so a warm mic lets the permit tone play at once.
 *
 * <p>The window starts or restarts on our own PTT release and on the end of a remote speaker's
 * spurt. A remote end while the mic is cold does not start it at once: starting the mic would
 * cut the receive-side roger beep and the tail still playing, so the window waits for
 * {@link #onOutputDrained} (the speaker has fallen silent). A remote spurt or our own press
 * before then cancels that wait.
 *
 * <p>Pure state, no Android: times are {@code SystemClock.uptimeMillis()}-style milliseconds
 * from the caller. Thread-safe.
 */
public final class MicWarmWindow {
    /** How long the mic stays warm after the last conversation activity. */
    public static final long WINDOW_MS = 10_000L;

    /**
     * Longest a remote spurt keeps an expired window's mic on: covers a spurt whose end event
     * was lost (disconnect), so the mic cannot stay on for good. Above the server's floor hold limit
     * (rustptt_wire::timing::FLOOR_MAX_HOLD_MS, 65 s); java_abi.rs checks it.
     */
    public static final long MAX_REMOTE_SPURT_HOLD_MS = 90_000L;
    /** Longest an ended spurt's output may take to drain before the mic may cool anyway. */
    public static final long MAX_DRAIN_HOLD_MS = 5_000L;

    private final long mWindowMs;
    /** When the current remote spurt started, or ended while awaiting the drain. */
    private long mRemoteSinceMs;
    /** End of the current window, or 0 when there is none. */
    private long mWarmUntilMs;
    /** A remote speaker is talking (its spurt has started and not ended). */
    private boolean mRemoteTalking;
    /** A remote spurt ended while the mic was cold: start the window once the speaker drains. */
    private boolean mAwaitingDrain;

    public MicWarmWindow() {
        this(WINDOW_MS);
    }

    public MicWarmWindow(long windowMs) {
        mWindowMs = windowMs;
    }

    /** Our own PTT press ended while the mic was capturing: (re)start the window. */
    public synchronized void onLocalRelease(long nowMs) {
        mAwaitingDrain = false;
        mWarmUntilMs = nowMs + mWindowMs;
    }

    /** A press takes over the mic itself: a pending remote-end start is no longer needed. */
    public synchronized void onLocalPress() {
        mAwaitingDrain = false;
    }

    public synchronized void onRemoteSpurtStart(long nowMs) {
        mRemoteTalking = true;
        mAwaitingDrain = false;
        mRemoteSinceMs = nowMs;
    }

    /**
     * A remote speaker's spurt ended in our channel.
     *
     * @return true if the mic is already warm and the window restarted now; false if the
     *         window waits for {@link #onOutputDrained}
     */
    public synchronized boolean onRemoteSpurtEnd(long nowMs) {
        mRemoteTalking = false;
        mRemoteSinceMs = nowMs;
        if (isWarmLocked(nowMs)) {
            mWarmUntilMs = nowMs + mWindowMs;
            mAwaitingDrain = false;
            return true;
        }
        mAwaitingDrain = true;
        return false;
    }

    /**
     * The speaker has fully played everything (roger beep and tail included).
     *
     * @return true if the caller must start the mic now for a new window
     */
    public synchronized boolean onOutputDrained(long nowMs) {
        if (!mAwaitingDrain || mRemoteTalking) {
            return false;
        }
        mAwaitingDrain = false;
        mWarmUntilMs = nowMs + mWindowMs;
        return true;
    }

    /** The mic should keep capturing (gate closed) right now. */
    public synchronized boolean isWarm(long nowMs) {
        return isWarmLocked(nowMs);
    }

    /**
     * A suspended mic was woken for the window: may it start now? Not if the window ran out
     * or a remote spurt began meanwhile (its start would invalidate the track playing it).
     * A refusal ends the window.
     */
    public synchronized boolean mayStartForWindow(long nowMs) {
        if (isWarmLocked(nowMs) && !mRemoteTalking) {
            return true;
        }
        mWarmUntilMs = 0L;
        return false;
    }

    /**
     * Record thread, mic idle: may it suspend? True once the window has run out (the window
     * is then cleared, so a later wake needs a new trigger), but never while a remote speaker
     * is talking or the output has not drained after one: on the G393 stopping the mic
     * invalidates every output track, which would cut the speech being played. The cooling
     * waits for the drain, which then restarts the window as usual (see
     * {@link #onOutputDrained}). Uses the same clock as {@link #onRemoteSpurtStart(long)}.
     */
    public synchronized boolean mayCool(long nowMs) {
        if (isWarmLocked(nowMs)) {
            return false;
        }
        if (mRemoteTalking && nowMs - mRemoteSinceMs < MAX_REMOTE_SPURT_HOLD_MS) {
            return false;
        }
        if (mAwaitingDrain && nowMs - mRemoteSinceMs < MAX_DRAIN_HOLD_MS) {
            return false;
        }
        mWarmUntilMs = 0L;
        return true;
    }

    public synchronized boolean isAwaitingDrain() {
        return mAwaitingDrain;
    }

    private boolean isWarmLocked(long nowMs) {
        return mWarmUntilMs != 0L && nowMs < mWarmUntilMs;
    }
}
