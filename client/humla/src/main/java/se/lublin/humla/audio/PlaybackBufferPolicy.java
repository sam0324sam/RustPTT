package se.lublin.humla.audio;

/**
 * How much of the AudioTrack's buffer to use. The track is always created with the system's
 * minimum (about 80 ms on the G393); a trial setting of 60 or 40 ms uses only part of it, so
 * speech reaches the speaker sooner. If playback then starves once, the whole buffer is used
 * again until the app restarts or the setting changes.
 *
 * <p>Pure logic, so it can be tested; {@link AudioOutput} applies the result.
 */
final class PlaybackBufferPolicy {
    /** Setting that keeps the whole buffer, and the default. */
    static final int FULL_MS = 80;

    private final int mSampleRate;
    private int mSettingMs = FULL_MS;
    private boolean mFellBack;
    /** Frames written without a pause since the track last ran empty on purpose. */
    private long mFlowFrames;
    private long mStarvedCount;
    private int mAskedFrames = -1;
    private int mGotFrames = -1;

    PlaybackBufferPolicy(int sampleRate) {
        mSampleRate = sampleRate;
    }

    /** Anything but 60 or 40 means the full buffer. A changed setting is a new try. */
    synchronized void onSetting(String value) {
        String trimmed = value == null ? "" : value.trim();
        int ms = "60".equals(trimmed) ? 60 : "40".equals(trimmed) ? 40 : FULL_MS;
        if (ms != mSettingMs) {
            mSettingMs = ms;
            mFellBack = false;
        }
    }

    synchronized int targetFrames(int capacityFrames) {
        if (mSettingMs == FULL_MS || mFellBack) {
            return capacityFrames;
        }
        return Math.min(capacityFrames, mSettingMs * mSampleRate / 1000);
    }

    /**
     * @param sizeFrames the track's current buffer size
     * @return the size to set now, or -1 if the track already has the best it gives
     */
    synchronized int sizeToRequest(int capacityFrames, int sizeFrames) {
        int target = targetFrames(capacityFrames);
        if (sizeFrames == target || (target == mAskedFrames && sizeFrames == mGotFrames)) {
            return -1;
        }
        mAskedFrames = target;
        return target;
    }

    /** The size the track reports after setting what {@link #sizeToRequest} returned. */
    synchronized void onSizeSet(int actualFrames) {
        mGotFrames = actualFrames;
    }

    /**
     * The track starts (or restarts) empty: after a pause, while primed without audio, or
     * because the system re-created it. The system counts that as an underrun too, so underruns
     * are ignored until the buffer has been full once.
     */
    synchronized void onFlowStart() {
        mFlowFrames = 0L;
    }

    /**
     * @param underruns new underruns since the previous chunk
     * @param bufferFrames buffer size in use
     * @return true if the buffer must grow back to its full size now
     */
    synchronized boolean onChunkWritten(int frames, int underruns, int bufferFrames) {
        boolean filled = mFlowFrames > bufferFrames;
        mFlowFrames += frames;
        if (underruns <= 0 || !filled) {
            return false;
        }
        mStarvedCount += underruns;
        if (mSettingMs == FULL_MS || mFellBack) {
            return false;
        }
        mFellBack = true;
        return true;
    }

    /** Underruns that interrupted running audio, since the app started. */
    synchronized long starvedCount() {
        return mStarvedCount;
    }

    synchronized String describe() {
        return mSettingMs + "ms" + (mFellBack ? " (fell back)" : "");
    }
}
