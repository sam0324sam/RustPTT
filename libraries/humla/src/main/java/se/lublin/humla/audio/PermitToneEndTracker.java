package se.lublin.humla.audio;

/**
 * Turns "the permit tone's last sample was written at frame N of the AudioTrack" into the
 * time that sample leaves the speaker, in {@link System#nanoTime()} time. Playback thread only.
 *
 * <p>The AudioTrack timestamp ({@code getTimestamp}) maps a presented frame position to the
 * time it was presented, so frame N is presented {@code (N - position) / rate} later. Until
 * the timestamp is usable the tracker waits; once the playback head has consumed frame N, or
 * the track is about to stop, it settles for the head position plus
 * {@link #FALLBACK_OUTPUT_LATENCY_NANOS}.
 */
final class PermitToneEndTracker {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /**
     * Mixer-to-speaker delay assumed when only the playback head is known: two 5 ms HAL
     * periods of the msm8909 low-latency output plus the codec, rounded up.
     */
    static final long FALLBACK_OUTPUT_LATENCY_NANOS = 20_000_000L;
    /** A timestamp-based result this far in the past is stale (e.g. right after a restore). */
    static final long MAX_PAST_NANOS = 100_000_000L;
    /** Nothing written to an 80 ms track can play more than this far in the future. */
    static final long MAX_FUTURE_NANOS = 400_000_000L;

    private long mTargetFrame = -1L;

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

    /**
     * @param timestampValid the AudioTrack returned a timestamp
     * @param tsFramePosition presented frame position of the timestamp
     * @param tsNanos when that frame was presented
     * @param headFrame playback head position
     * @param nowNanos current time
     * @param sampleRate output rate in Hz
     * @param mustSettle the track is about to stop, so answer now
     * @return when the tone's last sample leaves the speaker, or -1 to ask again later
     */
    long resolve(boolean timestampValid, long tsFramePosition, long tsNanos, long headFrame,
                 long nowNanos, int sampleRate, boolean mustSettle) {
        if (mTargetFrame < 0L) {
            return -1L;
        }
        if (timestampValid && tsNanos > 0L && tsFramePosition > 0L) {
            long at = tsNanos + (mTargetFrame - tsFramePosition) * NANOS_PER_SECOND / sampleRate;
            if (at >= nowNanos - MAX_PAST_NANOS && at <= nowNanos + MAX_FUTURE_NANOS) {
                mTargetFrame = -1L;
                return at;
            }
        }
        if (headFrame >= mTargetFrame || mustSettle) {
            long remainingFrames = Math.max(0L, mTargetFrame - headFrame);
            mTargetFrame = -1L;
            return nowNanos + remainingFrames * NANOS_PER_SECOND / sampleRate
                    + FALLBACK_OUTPUT_LATENCY_NANOS;
        }
        return -1L;
    }
}
