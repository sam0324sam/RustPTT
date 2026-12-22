package se.lublin.humla.audio;

/**
 * The permit tone of one PTT press, held until the server's GRANTED and, when the mic was
 * starting, the press's first captured frame. Kept apart from every other local tone, so that
 * another tone or a STOP played during the wait can never replace or drop it: only the end of
 * the press ({@link #cancel}) does.
 *
 * <p>Not thread-safe: the caller guards it with one lock.
 */
public final class PermitToneHold {
    private boolean mPending;
    private boolean mAwaitingFloor;
    private boolean mAwaitingMic;

    /** A new press: its permit tone waits for the floor, and for the mic if {@code needsMic}. */
    public void arm(boolean needsMic) {
        mPending = true;
        mAwaitingFloor = true;
        mAwaitingMic = needsMic;
    }

    /**
     * The floor was granted.
     *
     * @return {@link Release#PLAY} to play the tone now, {@link Release#LATER} if it still waits
     *         for the mic, {@link Release#GONE} if the press has no tone to play any more
     */
    public Release onGranted() {
        if (!mPending) {
            return Release.GONE;
        }
        mAwaitingFloor = false;
        return take() ? Release.PLAY : Release.LATER;
    }

    /** The press's mic delivered its first frame. @return true to play the tone now */
    public boolean onMicReady() {
        if (!mPending) {
            return false;
        }
        mAwaitingMic = false;
        return take();
    }

    /** The press ended (release, mic failure): its tone, if still held, never plays. */
    public void cancel() {
        mPending = false;
        mAwaitingFloor = false;
        mAwaitingMic = false;
    }

    /** The tone still waits (for the floor or the mic). */
    public boolean isPending() {
        return mPending;
    }

    private boolean take() {
        if (mAwaitingFloor || mAwaitingMic) {
            return false;
        }
        mPending = false;
        return true;
    }

    /** What {@link #onGranted} asks the caller to do. */
    public enum Release {
        PLAY,
        LATER,
        GONE
    }
}
