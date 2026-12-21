package se.lublin.humla.audio;

/**
 * Numbers permit tones so a tone-end report can be matched to the press that queued the tone.
 *
 * <p>The native mixer queues local tones in order and plays each to its end, so the k-th
 * permit-tone end event belongs to the k-th permit tone queued, except for tones a STOP
 * dropped from the queue (they never end). A report whose ordinal is not the current press's
 * tone is stale (for example the previous press's beep ending just after a new press was
 * granted) and must not open the new press's gate.
 *
 * <p>Thread-safe: tones are queued from the PTT/record threads, ends come from the playback
 * thread.
 */
public final class PermitToneSequence {
    private long mQueued;
    private long mEnded;

    /** A permit tone was queued; returns its ordinal (1, 2, ...). */
    public synchronized long onQueued() {
        return ++mQueued;
    }

    /** Every tone still queued was dropped (STOP): none of them will report an end. */
    public synchronized void onAllDropped() {
        mEnded = mQueued;
    }

    /**
     * The mixer reported a permit tone end.
     *
     * @return the ordinal of the tone that ended, or -1 if no tone is outstanding
     */
    public synchronized long onEnded() {
        if (mEnded >= mQueued) {
            return -1L;
        }
        return ++mEnded;
    }

    /** Ordinal of the newest tone queued, or 0 if none. */
    public synchronized long lastQueued() {
        return mQueued;
    }
}
