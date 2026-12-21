package se.lublin.humla.audio;

/**
 * Turns "the permit tone's last sample was written at frame N of the AudioTrack" into the
 * time that sample leaves the speaker, in {@link System#nanoTime()} time, from what the system
 * reports, never from listening for the tone. Playback thread only.
 *
 * <p>Fallback chain, best first; the level used is reported with the result:
 * <ol>
 *   <li>{@link Level#TIMESTAMP}: {@code AudioTrack.getTimestamp} maps a presented frame to the
 *       time it was presented, so frame N is presented {@code (N - position) / rate} later.</li>
 *   <li>{@link Level#SYSTEM_LATENCY}: once the playback head (frames the mixer has taken) has
 *       reached N, it plays after the latency the system reports for the output below the
 *       track buffer (AudioTrack's hidden {@code getLatency()} minus the buffer).</li>
 *   <li>{@link Level#DEFAULT}: as above with {@link #DEFAULT_OUTPUT_LATENCY_NANOS}.</li>
 * </ol>
 *
 * <p>Errors are biased towards an EARLY end. The TX gate opens at this end, retroactively, so
 * an early answer only lets the last few ms of the 50 ms beep into TX, while a late one would
 * cut the talker's first word: after hearing a beep a person needs at least ~150 ms before
 * speech starts, so nothing of value is captured in the margin given away. Hence the default
 * latency is small and stale or absurd timestamps fall through to the head-based levels.
 */
final class PermitToneEndTracker {
    enum Level { TIMESTAMP, SYSTEM_LATENCY, DEFAULT }

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /**
     * Mixer-to-speaker delay assumed when the system reports none: deliberately below what
     * real outputs show (20-45 ms on the msm8909 low-latency path), see the class comment.
     *
     * <p>Deliberate trade-off, kept after review: only when no timestamp is available, this
     * default and the capture side's read-time clock (CaptureClock without
     * {@code AudioRecord.getTimestamp}, which dates frames up to one HAL period late) both err
     * towards an early gate. Together they can let the last ~10-40 ms of the 50 ms beep into
     * TX. That is accepted on purpose: a late gate would cut the first word, an early one
     * only sends a beep tail nobody talks over. With timestamps (the G393's output) the gate
     * is exact.
     */
    static final long DEFAULT_OUTPUT_LATENCY_NANOS = 10_000_000L;
    /** A reported HAL latency above this is not believed (it would delay the gate). */
    static final long MAX_SYSTEM_LATENCY_NANOS = 200_000_000L;
    /** A timestamp-based result this far in the past is stale (e.g. right after a restore). */
    static final long MAX_PAST_NANOS = 100_000_000L;
    /** Nothing written to the track can play more than this far in the future. */
    static final long MAX_FUTURE_NANOS = 400_000_000L;

    private long mTargetFrame = -1L;
    private Level mLastLevel = Level.DEFAULT;

    /** The tone ended at {@code frame} (frames written since play(), counting from 0). */
    void onToneEndWritten(long frame) {
        mTargetFrame = frame;
    }

    boolean isPending() {
        return mTargetFrame >= 0L;
    }

    void cancel() {
        mTargetFrame = -1L;
    }

    /** The level that produced the last non-negative {@link #resolve} result. */
    Level lastLevel() {
        return mLastLevel;
    }

    /**
     * @param timestampValid the AudioTrack returned a timestamp
     * @param tsFramePosition presented frame position of the timestamp
     * @param tsNanos when that frame was presented
     * @param headFrame playback head position
     * @param nowNanos current time
     * @param sampleRate output rate in Hz
     * @param systemLatencyNanos output latency below the track buffer as the system reports
     *                           it, or -1 if it reports none
     * @param mustSettle the track is about to stop, so answer now
     * @return when the tone's last sample leaves the speaker, or -1 to ask again later
     */
    long resolve(boolean timestampValid, long tsFramePosition, long tsNanos, long headFrame,
                 long nowNanos, int sampleRate, long systemLatencyNanos, boolean mustSettle) {
        if (mTargetFrame < 0L) {
            return -1L;
        }
        if (timestampValid && tsNanos > 0L && tsFramePosition > 0L) {
            long at = tsNanos + (mTargetFrame - tsFramePosition) * NANOS_PER_SECOND / sampleRate;
            if (at >= nowNanos - MAX_PAST_NANOS && at <= nowNanos + MAX_FUTURE_NANOS) {
                mTargetFrame = -1L;
                mLastLevel = Level.TIMESTAMP;
                return at;
            }
        }
        if (headFrame >= mTargetFrame || mustSettle) {
            long remainingFrames = Math.max(0L, mTargetFrame - headFrame);
            mTargetFrame = -1L;
            long latency;
            if (systemLatencyNanos >= 0L && systemLatencyNanos <= MAX_SYSTEM_LATENCY_NANOS) {
                latency = systemLatencyNanos;
                mLastLevel = Level.SYSTEM_LATENCY;
            } else {
                latency = DEFAULT_OUTPUT_LATENCY_NANOS;
                mLastLevel = Level.DEFAULT;
            }
            return nowNanos + remainingFrames * NANOS_PER_SECOND / sampleRate + latency;
        }
        return -1L;
    }
}
