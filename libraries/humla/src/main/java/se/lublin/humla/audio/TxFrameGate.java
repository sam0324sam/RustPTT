package se.lublin.humla.audio;

/**
 * Decides which captured PTT frames may be encoded. Record thread only.
 *
 * <p>The mic starts as soon as PTT is granted, while the permit tone still plays, so the
 * frames captured before the gate time (the tone's acoustic end) are dropped. The gate time
 * comes from {@link se.lublin.humla.audio.inputmode.ToggleInputMode}; frame times come from
 * {@link CaptureClock}. Both are {@link System#nanoTime()} values.
 *
 * <p>Once a frame is admitted the gate stays open until PTT is off, so jitter in the frame
 * time estimate never cuts a hole into speech.
 */
public final class TxFrameGate {
    /**
     * Safety net: frames whose time looks older than the gate are dropped for at most this
     * many 10 ms frames after talk-on, so a broken capture clock delays speech by 300 ms at
     * worst instead of muting it.
     */
    static final int MAX_PRE_GATE_DROPS = 30;

    private boolean mOpen;
    private int mDrops;

    /**
     * @param talkOn PTT is on and the user is not muted
     * @param gateOpenNanos frames captured before this time are dropped
     * @param frameStartNanos capture time of the frame's first sample
     * @return true if the frame may be encoded and sent
     */
    public boolean admit(boolean talkOn, long gateOpenNanos, long frameStartNanos) {
        if (!talkOn) {
            mOpen = false;
            mDrops = 0;
            return false;
        }
        if (mOpen) {
            return true;
        }
        if (frameStartNanos >= gateOpenNanos || mDrops >= MAX_PRE_GATE_DROPS) {
            mOpen = true;
            return true;
        }
        mDrops++;
        return false;
    }

    /** Frames dropped since talk-on because they were captured before the gate. */
    public int droppedBeforeGate() {
        return mDrops;
    }
}
