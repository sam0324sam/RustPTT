package se.lublin.mumla.update;

/**
 * Decides when a downloaded update may be installed. Installing kills the app for several seconds,
 * so it waits for a quiet spell. It also waits for the pocket lock to be opened: the app comes back
 * unlocked, which must not happen in a pocket.
 */
final class InstallGate {
    static final long QUIET_MS = 5_000L;
    /** A speaker who left in mid-sentence can stay marked as talking; do not wait for that forever. */
    static final long MAX_REMOTE_WAIT_MS = 120_000L;

    private final long mStartMs;
    private long mQuietSinceMs = -1;

    InstallGate(long nowMs) {
        mStartMs = nowMs;
    }

    /**
     * Ask repeatedly, about once a second.
     *
     * @param selfBusy   this radio is transmitting or pocket-locked
     * @param remoteBusy somebody else is talking
     */
    boolean mayStart(long nowMs, boolean selfBusy, boolean remoteBusy) {
        if (selfBusy || (remoteBusy && nowMs - mStartMs < MAX_REMOTE_WAIT_MS)) {
            mQuietSinceMs = -1;
            return false;
        }
        if (mQuietSinceMs < 0) {
            mQuietSinceMs = nowMs;
        }
        return nowMs - mQuietSinceMs >= QUIET_MS;
    }
}
