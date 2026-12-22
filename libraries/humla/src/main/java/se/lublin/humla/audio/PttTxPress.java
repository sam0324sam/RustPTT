package se.lublin.humla.audio;

import java.util.Locale;

/**
 * One granted PTT press on the gated capture path: when its mic became ready, when the
 * permit tone was queued and presented, where the TX gate fell, and when the first frame
 * was encoded and the first packet sent.
 *
 * <p>The mic is ready when it has delivered a real captured frame after the press (or, inside
 * the conversation warm window, when it is already delivering frames). Only then may the
 * permit tone be queued: whatever the device's start-up time, the mic is capturing before
 * the beep can be heard. No fixed waits, except the {@link #MIC_READY_TIMEOUT_NANOS} upper
 * bound for a mic that never starts.
 *
 * <p>Fields are written from the PTT, record and playback threads; all are volatile and each
 * is written once per press.
 */
public final class PttTxPress {
    /** A mic that has delivered no frame this long after the press has failed to start. */
    public static final long MIC_READY_TIMEOUT_NANOS = 1_500_000_000L;

    private final long mPressNanos;
    private final long mArmNanos;
    private volatile long mMicReadyNanos = -1L;
    private volatile boolean mMicWasWarm;
    private volatile long mToneQueuedNanos = -1L;
    private volatile long mToneOrdinal = -1L;
    private volatile long mBeepStartNanos = -1L;
    private volatile long mBeepEndNanos = -1L;
    private volatile String mBeepLevel = "-";
    private volatile long mGateNanos = -1L;
    private volatile String mGateSource = "-";
    private volatile long mFirstEncodedCaptureNanos = -1L;
    private volatile long mFirstEncodedAtNanos = -1L;
    private volatile int mBacklogFrames;
    /** Floor control outcome (see FloorPress.diag in the app); "-" until the press ends. */
    private volatile String mFloor = "-";
    private volatile boolean mGateBeforeRing;
    private volatile long mFirstPacketNanos = -1L;
    private volatile int mQueueHighWater;
    private volatile long mReleaseNanos = -1L;

    public PttTxPress(long pressNanos, long armNanos) {
        mPressNanos = pressNanos;
        mArmNanos = armNanos;
    }

    /**
     * The press was armed.
     *
     * @param micLive the mic is already delivering frames (warm window)
     * @return true if the mic is ready now
     */
    public boolean onArm(boolean micLive) {
        if (micLive) {
            mMicWasWarm = true;
            mMicReadyNanos = mArmNanos;
            return true;
        }
        return false;
    }

    /**
     * A captured frame arrived (read returned data) while the press is armed.
     *
     * @return true if this frame made the mic ready (the first one)
     */
    public boolean onFrame(long readNanos) {
        if (mMicReadyNanos >= 0L) {
            return false;
        }
        mMicReadyNanos = readNanos;
        return true;
    }

    public boolean isMicReady() {
        return mMicReadyNanos >= 0L;
    }

    /** True once the mic has had {@link #MIC_READY_TIMEOUT_NANOS} and still delivered nothing. */
    public boolean isMicReadyOverdue(long nowNanos) {
        return mMicReadyNanos < 0L && nowNanos - mArmNanos >= MIC_READY_TIMEOUT_NANOS;
    }

    public long micReadyNanos() {
        return mMicReadyNanos;
    }

    public void onToneQueued(long nanos) {
        onToneQueued(nanos, -1L);
    }

    /** The permit tone was queued as tone {@code toneOrdinal} (see PermitToneSequence). */
    public void onToneQueued(long nanos, long toneOrdinal) {
        if (mToneQueuedNanos < 0L) {
            mToneQueuedNanos = nanos;
            mToneOrdinal = toneOrdinal;
        }
    }

    /** This press's permit tone, or -1 before it was queued. */
    public long toneOrdinal() {
        return mToneOrdinal;
    }

    /** A tone report names this press's tone (a stale one from an earlier press does not). */
    public boolean isOwnTone(long toneOrdinal) {
        return mToneOrdinal >= 0L && toneOrdinal == mToneOrdinal;
    }

    public long toneQueuedNanos() {
        return mToneQueuedNanos;
    }

    public void onBeepPresented(long startNanos, long endNanos, String level) {
        mBeepStartNanos = startNanos;
        mBeepEndNanos = endNanos;
        mBeepLevel = level;
    }

    public void onGate(long gateNanos, String source) {
        mGateNanos = gateNanos;
        mGateSource = source;
    }

    public void onFirstEncoded(long captureNanos, long atNanos, int backlogFrames,
                               boolean gateBeforeRing) {
        if (mFirstEncodedCaptureNanos < 0L) {
            mFirstEncodedCaptureNanos = captureNanos;
            mFirstEncodedAtNanos = atNanos;
            mBacklogFrames = backlogFrames;
            mGateBeforeRing = gateBeforeRing;
        }
    }

    public boolean hasEncoded() {
        return mFirstEncodedCaptureNanos >= 0L;
    }

    public void onPacketSent(long nanos) {
        if (mFirstPacketNanos < 0L) {
            mFirstPacketNanos = nanos;
        }
    }

    public void onQueueHighWater(int packets) {
        mQueueHighWater = Math.max(mQueueHighWater, packets);
    }

    public void onRelease(long nanos) {
        if (mReleaseNanos < 0L) {
            mReleaseNanos = nanos;
        }
    }

    /** gate - beep acoustic end in ms (negative = the gate opened early), or null. */
    public Long gateMinusBeepEndMs() {
        if (mGateNanos < 0L || mBeepEndNanos < 0L) {
            return null;
        }
        return (mGateNanos - mBeepEndNanos) / 1_000_000L;
    }

    /** The mic was capturing before the beep could be heard (the key acceptance check). */
    public boolean micReadyBeforeBeep() {
        return mMicReadyNanos >= 0L && mBeepStartNanos >= 0L && mMicReadyNanos <= mBeepStartNanos;
    }

    private final java.util.concurrent.atomic.AtomicBoolean mSummaryLogged =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * True the first time only: a press logs its summary once, although a press that ends
     * early (DENIED) goes through release again at the real key-up.
     */
    public boolean claimSummaryLog() {
        return mSummaryLogged.compareAndSet(false, true);
    }

    /** One line, times in ms from the press. */
    public String summary() {
        return String.format(Locale.ROOT,
                "press=0 micReady=%s%s beepQueued=%s beep=%s..%s(%s) gate=%s(%s) gate-beepEnd=%s"
                        + " firstEncoded=%s(capture %s, backlog %d frames%s) firstPacket=%s"
                        + " queueHWM=%d released=%s micBeforeBeep=%s floor=%s",
                rel(mMicReadyNanos), mMicWasWarm ? "(warm)" : "", rel(mToneQueuedNanos),
                rel(mBeepStartNanos), rel(mBeepEndNanos), mBeepLevel,
                rel(mGateNanos), mGateSource,
                gateMinusBeepEndMs() == null ? "-" : gateMinusBeepEndMs() + "ms",
                rel(mFirstEncodedAtNanos), rel(mFirstEncodedCaptureNanos), mBacklogFrames,
                mGateBeforeRing ? ", GATE BEFORE RING" : "",
                rel(mFirstPacketNanos), mQueueHighWater, rel(mReleaseNanos),
                micReadyBeforeBeep() ? "yes" : (mBeepStartNanos < 0L ? "-" : "NO"), mFloor);
    }

    /** Floor control: this press's outcome for the summary's floor field. */
    public void setFloor(String floor) {
        mFloor = floor;
    }

    private String rel(long nanos) {
        return nanos < 0L ? "-" : Long.toString((nanos - mPressNanos) / 1_000_000L);
    }
}
