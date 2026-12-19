package se.lublin.humla.audio;

/**
 * Decides who releases {@link AudioInput}'s native resources: shutdown() when no record thread
 * is running, otherwise the last record thread to exit. shutdown() only waits a bounded time
 * for the record thread, so a stuck thread (e.g. blocked in a stalled TLS write) may still be
 * using the AudioRecord when shutdown() returns; releasing it then would crash that thread.
 */
final class RecordReleaseGate {
    /** Record threads started and not yet exited (more than one if a stuck thread was replaced). */
    private int mRunning;
    /** shutdown() found a running thread and handed the release to it. */
    private boolean mReleasePending;

    /** Called by startRecording() before Thread.start(). */
    synchronized void threadStarted() {
        mRunning++;
    }

    /**
     * Called by shutdown() after stopping the record thread.
     *
     * @return true if no record thread is running and the caller must release now; false if
     * a thread is still running, in which case the release is left to it.
     */
    synchronized boolean shutdownMayRelease() {
        if (mRunning == 0) {
            return true;
        }
        mReleasePending = true;
        return false;
    }

    /**
     * Called by the record thread as it exits.
     *
     * @return true if shutdown() already ran and this was the last running thread, so the caller
     * must release.
     */
    synchronized boolean threadExitingMustRelease() {
        if (mRunning > 0) {
            mRunning--;
        }
        if (mRunning == 0 && mReleasePending) {
            mReleasePending = false;
            return true;
        }
        return false;
    }
}
