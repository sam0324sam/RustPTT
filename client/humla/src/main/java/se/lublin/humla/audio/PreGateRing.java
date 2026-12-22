package se.lublin.humla.audio;

/**
 * Captured PTT frames held from the moment the mic is ready until the TX gate is known, so the
 * gate can be applied retroactively in the sample domain: encoding starts at the first sample
 * captured at or after the permit tone's end, however late the thread that learns that end
 * runs. Nothing captured after the beep is lost while the ring covers the delay.
 *
 * <p>Each frame keeps its capture time (the {@link System#nanoTime()} of its first sample).
 * Record thread only.
 */
public final class PreGateRing {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final short[][] mFrames;
    private final int[] mLengths;
    private final long[] mStartNanos;
    private int mHead; // index of the oldest frame
    private int mCount;
    private long mDropped;

    /**
     * @param capacityFrames frames kept; the oldest is overwritten when full
     * @param frameSize      samples per frame
     */
    public PreGateRing(int capacityFrames, int frameSize) {
        mFrames = new short[capacityFrames][frameSize];
        mLengths = new int[capacityFrames];
        mStartNanos = new long[capacityFrames];
    }

    /** Frames needed to hold {@code ms} of audio in {@code frameSize}-sample frames. */
    public static int framesFor(long ms, int frameSize, int sampleRate) {
        long frameMs = Math.max(1L, frameSize * 1000L / sampleRate);
        return (int) ((ms + frameMs - 1) / frameMs);
    }

    public void push(short[] frame, int length, long startNanos) {
        int slot;
        if (mCount == mFrames.length) {
            slot = mHead;
            mHead = (mHead + 1) % mFrames.length;
            mDropped++;
        } else {
            slot = (mHead + mCount) % mFrames.length;
            mCount++;
        }
        int n = Math.min(length, mFrames[slot].length);
        System.arraycopy(frame, 0, mFrames[slot], 0, n);
        mLengths[slot] = n;
        mStartNanos[slot] = startNanos;
    }

    public int size() {
        return mCount;
    }

    /** Frames overwritten because the ring was full (since the last {@link #clear()}). */
    public long droppedFrames() {
        return mDropped;
    }

    public void clear() {
        mHead = 0;
        mCount = 0;
        mDropped = 0;
    }

    /** Copies the i-th oldest frame into {@code dst}; returns its length. */
    public int copy(int i, short[] dst) {
        int slot = (mHead + i) % mFrames.length;
        int n = mLengths[slot];
        System.arraycopy(mFrames[slot], 0, dst, 0, n);
        return n;
    }

    public long startNanos(int i) {
        return mStartNanos[(mHead + i) % mFrames.length];
    }

    /**
     * Where encoding starts for a gate at {@code gateNanos}.
     *
     * <p>The frames held were read back to back, so their samples are contiguous; their start
     * times, though, are estimates (without a capture timestamp: read end minus the frame's
     * length), and reads come in bursts of one HAL period, which leaves gaps between periods
     * and puts every estimate at or after the true capture time. So the timeline is rebuilt
     * gap-free: each frame starts no later than any other frame's estimate shifted by the
     * frames between them. That keeps the selection on the early side of the gate.
     *
     * @return the frame and the samples to silence at its start, or null to wait for more
     *         frames (the gate lies past the end of the newest one)
     */
    public Selection select(long gateNanos, int sampleRate) {
        if (mCount == 0) {
            return null;
        }
        long[] start = new long[mCount];
        long[] length = new long[mCount];
        for (int i = 0; i < mCount; i++) {
            int slot = (mHead + i) % mFrames.length;
            length[i] = mLengths[slot] * NANOS_PER_SECOND / sampleRate;
            start[i] = mStartNanos[slot];
        }
        // Every estimate is an upper bound on the true start, and frame i+1 starts exactly where
        // frame i ends; so each start is at most min over all frames j of (est[j] shifted by
        // the lengths between i and j). Two passes compute that.
        for (int i = mCount - 2; i >= 0; i--) {
            start[i] = Math.min(start[i], start[i + 1] - length[i]);
        }
        for (int i = 1; i < mCount; i++) {
            start[i] = Math.min(start[i], start[i - 1] + length[i - 1]);
        }
        long[] end = new long[mCount];
        for (int i = 0; i < mCount; i++) {
            end[i] = start[i] + length[i];
        }
        for (int i = 0; i < mCount; i++) {
            if (gateNanos < end[i]) {
                if (gateNanos <= start[i]) {
                    // Gate before this frame: it starts here, whole. For i == 0 the gate is
                    // older than anything held (ring too short, or the gate was early).
                    return new Selection(i, 0, i == 0 && gateNanos < start[i], start[i]);
                }
                int slot = (mHead + i) % mFrames.length;
                int skip = (int) ((gateNanos - start[i]) * sampleRate / NANOS_PER_SECOND);
                return new Selection(i, Math.min(skip, mLengths[slot]), false, gateNanos);
            }
        }
        return null;
    }

    /** Where encoding starts: frame {@link #index}, with its first {@link #silenceSamples} zeroed. */
    public static final class Selection {
        public final int index;
        public final int silenceSamples;
        /** The gate is older than the oldest frame held: audio before it was not kept. */
        public final boolean gateBeforeRing;
        /** Capture time of the first sample encoded (on the rebuilt, gap-free timeline). */
        public final long captureNanos;

        Selection(int index, int silenceSamples, boolean gateBeforeRing, long captureNanos) {
            this.index = index;
            this.silenceSamples = silenceSamples;
            this.gateBeforeRing = gateBeforeRing;
            this.captureNanos = captureNanos;
        }
    }
}
