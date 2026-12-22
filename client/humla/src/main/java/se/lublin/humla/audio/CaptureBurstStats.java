package se.lublin.humla.audio;

/**
 * Per-PTT-burst capture timing for the MumlaTxDiag log line. Record thread only.
 *
 * <p>In PTT mode the frame callback that sees the release also suspends the mic and then
 * blocks until the next press. That frame's "processing" time is the idle gap between two
 * transmissions (110 s was logged as maxProcess), so {@link #endBurst()} drops it.
 */
final class CaptureBurstStats {
    private long mFrames;
    private long mShortReads;
    private long mMaxReadIntervalUs;
    private long mMaxReadBlockUs;
    private long mMaxProcessUs;
    private long mLastReadEndNs;
    private boolean mDropInFlightFrame;

    void onFrameRead(long readStartNs, long readEndNs, int shortsRead, int frameSize) {
        if (mLastReadEndNs != 0L) {
            mMaxReadIntervalUs = Math.max(mMaxReadIntervalUs, (readEndNs - mLastReadEndNs) / 1000L);
        }
        mLastReadEndNs = readEndNs;
        mMaxReadBlockUs = Math.max(mMaxReadBlockUs, (readEndNs - readStartNs) / 1000L);
        mFrames++;
        if (shortsRead < frameSize) {
            mShortReads++;
        }
    }

    void onFrameProcessed(long readEndNs, long processEndNs) {
        if (mDropInFlightFrame) {
            mDropInFlightFrame = false;
            return;
        }
        mMaxProcessUs = Math.max(mMaxProcessUs, (processEndNs - readEndNs) / 1000L);
    }

    /**
     * Returns the burst summary and starts a new burst. Called from inside the frame callback,
     * so the frame being processed now is dropped from the next burst's timing.
     */
    String endBurst() {
        String summary = "frames=" + mFrames
                + " shortReads=" + mShortReads
                + " maxReadInterval=" + (mMaxReadIntervalUs / 1000L) + "ms"
                + " maxReadBlock=" + (mMaxReadBlockUs / 1000L) + "ms"
                + " maxProcess=" + (mMaxProcessUs / 1000L) + "ms";
        mFrames = 0L;
        mShortReads = 0L;
        mMaxReadIntervalUs = 0L;
        mMaxReadBlockUs = 0L;
        mMaxProcessUs = 0L;
        mLastReadEndNs = 0L;
        mDropInFlightFrame = true;
        return summary;
    }
}
