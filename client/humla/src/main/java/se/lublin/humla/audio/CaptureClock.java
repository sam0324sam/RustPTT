package se.lublin.humla.audio;

/**
 * Estimates when a frame read from AudioRecord was captured, in {@link System#nanoTime()}
 * time. Record thread only.
 *
 * <p>The AudioRecord timestamp ({@code getTimestamp(.., TIMEBASE_MONOTONIC)}) maps a frame
 * position, counted in frames read since the AudioRecord was created, to the time it was
 * captured. Without a believable timestamp the frame is assumed to have just been captured
 * (no backlog), which is true while the record thread keeps up.
 */
final class CaptureClock {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /** A frame cannot be captured after it was read; allow for clock rounding. */
    static final long MAX_FUTURE_NANOS = 2_000_000L;
    /** More backlog than the 80 ms AudioRecord buffer plus a stall means a bad timestamp. */
    static final long MAX_BACKLOG_NANOS = 500_000_000L;

    private long mTimestampFrames;
    private long mFallbackFrames;

    /**
     * @param timestampValid AudioRecord returned a timestamp
     * @param tsFramePosition the timestamp's frame position
     * @param tsNanos the time that frame was captured
     * @param framesReadTotal frames read since creation, including this frame
     * @param frames frames in this read
     * @param sampleRate capture rate in Hz
     * @param readEndNanos when the read returned
     * @return capture time of the frame's first sample
     */
    long frameStartNanos(boolean timestampValid, long tsFramePosition, long tsNanos,
                         long framesReadTotal, int frames, int sampleRate, long readEndNanos) {
        long frameNanos = frames * NANOS_PER_SECOND / sampleRate;
        if (timestampValid && tsNanos > 0L) {
            long endNanos = tsNanos
                    + (framesReadTotal - tsFramePosition) * NANOS_PER_SECOND / sampleRate;
            if (endNanos <= readEndNanos + MAX_FUTURE_NANOS
                    && endNanos >= readEndNanos - MAX_BACKLOG_NANOS) {
                mTimestampFrames++;
                return endNanos - frameNanos;
            }
        }
        mFallbackFrames++;
        return readEndNanos - frameNanos;
    }

    /** Diagnostic summary since the last call; resets the counters. */
    String takeSummary() {
        String summary = "clock=ts:" + mTimestampFrames + "/fallback:" + mFallbackFrames;
        mTimestampFrames = 0L;
        mFallbackFrames = 0L;
        return summary;
    }
}
