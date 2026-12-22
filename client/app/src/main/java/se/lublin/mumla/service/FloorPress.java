package se.lublin.mumla.service;

import androidx.annotation.NonNull;

/**
 * One PTT press. The server is the only judge of who talks: the press sends REQUEST at once,
 * in parallel with the mic warm-up, and the permit beep plays only once the mic is ready AND
 * the floor is GRANTED; no voice goes on the wire before that ({@link #mayTransmit}). GRANTED
 * or DENIED also answers the liveness question; no answer within {@link #ANSWER_TIMEOUT_MS}
 * takes the server-down path.
 *
 * <p>Pure decision logic with no Android or timing dependency: {@link PttController} feeds it
 * events on the PTT thread and carries out the {@link Actions}.
 */
final class FloorPress {
    /** No GRANTED or DENIED this long after the press: the server is taken for down. */
    static final long ANSWER_TIMEOUT_MS = 2_000L;
    /** Key-up to RELEASE at the latest when no voice terminator is reported. */
    static final long RELEASE_DEADLINE_MS = 500L;

    /** What the controller does on behalf of a press. */
    interface Actions {
        void sendRequest(int requestId);

        /** The mic is ready and the floor granted: let the permit beep play (and the gate follow). */
        void playPermit();

        /** Someone else holds the floor: busy feedback, the press ends without TX. */
        void deny(int holderSession, @NonNull String reason);

        /** No GRANTED or DENIED in time: server-down tone and reconnect. */
        void serverDown(long elapsedMs);

        /** The server took the floor away while we held it: end TX with that reason's feedback. */
        void revoke(@NonNull String reason);

        void sendRelease(int requestId);
    }

    enum State {
        /** REQUEST sent, no answer yet. */
        REQUESTED,
        GRANTED,
        DENIED,
        /** No answer within {@link #ANSWER_TIMEOUT_MS}. */
        NO_ANSWER,
        REVOKED
    }

    private final int mRequestId;
    private final long mPressMs;
    private final Actions mActions;
    private State mState = State.REQUESTED;
    private boolean mAnswered;
    private boolean mMicReady;
    private boolean mPermitPlayed;
    private boolean mKeyUp;
    private boolean mReleaseSent;
    private long mGrantedAfterMs = -1L;
    private String mRevokeReason = "";

    /** Sends REQUEST {@code requestId} at once. */
    FloorPress(int requestId, long pressMs, @NonNull Actions actions) {
        mRequestId = requestId;
        mPressMs = pressMs;
        mActions = actions;
        actions.sendRequest(requestId);
    }

    int requestId() {
        return mRequestId;
    }

    State state() {
        return mState;
    }

    boolean isKeyUp() {
        return mKeyUp;
    }

    /** The beep was let through (mic ready and granted): the press may have transmitted. */
    boolean permitPlayed() {
        return mPermitPlayed;
    }

    /** True while this press holds the floor and the key is down. */
    boolean holdsFloor() {
        return mState == State.GRANTED && !mKeyUp;
    }

    /**
     * True only while the floor is granted, its beep was let through and the key is down: the
     * one state in which the TX gate may open and voice go out.
     */
    boolean mayTransmit() {
        return holdsFloor() && mPermitPlayed;
    }

    /** The press's mic delivered its first frame (or needs no warm-up). */
    void onMicReady() {
        if (mMicReady) {
            return;
        }
        mMicReady = true;
        maybePlayPermit();
    }

    /** @return true if this answer was for this press and changed it */
    boolean onGranted(int requestId, long nowMs) {
        if (requestId != mRequestId || mAnswered) {
            return false;
        }
        mAnswered = true;
        if (mState != State.REQUESTED) {
            return false;
        }
        mState = State.GRANTED;
        mGrantedAfterMs = nowMs - mPressMs;
        if (mKeyUp) {
            // A quick tap released before the grant: RELEASE is already on its way; no beep.
            return true;
        }
        maybePlayPermit();
        return true;
    }

    /** @return true if this answer was for this press and changed it */
    boolean onDenied(int requestId, int holderSession, @NonNull String reason) {
        if (requestId != mRequestId || mAnswered) {
            return false;
        }
        mAnswered = true;
        if (mState != State.REQUESTED) {
            return false;
        }
        mState = State.DENIED;
        if (!mKeyUp) {
            mActions.deny(holderSession, reason);
        }
        return true;
    }

    /** {@link #ANSWER_TIMEOUT_MS} after the press. Fires even after a quick tap: a dead server is still found. */
    void onAnswerTimeout(long nowMs) {
        if (mAnswered || mState != State.REQUESTED) {
            return;
        }
        mState = State.NO_ANSWER;
        mActions.serverDown(nowMs - mPressMs);
    }

    /** REVOKED from the server. Only a held floor can be revoked. */
    void onRevoked(@NonNull String reason) {
        if (mState != State.GRANTED || mKeyUp) {
            return;
        }
        mState = State.REVOKED;
        mRevokeReason = reason;
        mActions.revoke(reason);
    }

    /** REVOKED-like reason for a floor the server gave to someone else or freed under us. */
    static final String REASON_LOST = "lost";

    /**
     * IDLE ({@code idle}) or TAKEN for {@code session} while this press may hold the floor. While
     * it holds the floor, an IDLE (for anyone, ourselves included: a late terminator of an older
     * spurt freed it) or a TAKEN naming another session means the floor is gone: TX must end
     * with the floor-lost feedback, like REVOKED, instead of talking into a dropped floor.
     *
     * @return true if the press lost the floor
     */
    boolean onFloorChanged(boolean idle, int session, int ownSession) {
        if (!holdsFloor() || (!idle && session == ownSession)) {
            return false;
        }
        mState = State.REVOKED;
        mRevokeReason = REASON_LOST;
        mActions.revoke(REASON_LOST);
        return true;
    }

    /**
     * Key up (or any other end of the press). A press that has sent voice sends RELEASE after
     * its terminator ({@link #onTerminatorSent}, or {@link #onReleaseDeadline} at the latest);
     * one that sent nothing (not granted yet, granted but the beep never played, or released
     * while the beep played, before the TX gate opened) sends it now.
     *
     * @return true if the press had the floor and its beep played (it may have transmitted)
     */
    boolean onKeyUp() {
        return onKeyUp(true);
    }

    /**
     * @param txGateOpened false when the key went up before the TX gate opened: no voice (and so
     *                     no terminator) of this press can follow, and RELEASE goes out now
     *                     instead of after {@link #RELEASE_DEADLINE_MS}, which would hold the
     *                     floor against the next press for half a second
     */
    boolean onKeyUp(boolean txGateOpened) {
        if (mKeyUp) {
            return false;
        }
        mKeyUp = true;
        boolean transmitted = mState == State.GRANTED && mPermitPlayed;
        if (mState == State.REQUESTED
                || (mState == State.GRANTED && (!mPermitPlayed || !txGateOpened))) {
            sendRelease();
        }
        return transmitted;
    }

    /**
     * Whether this press still wants (or holds) the floor: held or asked for and the key down,
     * or after key up while its RELEASE waits for the voice terminator. A GRANTED arriving when
     * no press wants the floor (late, after a no-answer or a network stall) must be RELEASEd
     * at once, or the floor stays blocked until the server's dead-man frees it.
     */
    boolean wantsFloor() {
        if (mKeyUp) {
            return awaitsTerminator();
        }
        return mState == State.REQUESTED || mState == State.GRANTED;
    }

    /** True after key up while RELEASE waits for the voice terminator. */
    boolean awaitsTerminator() {
        return mKeyUp && mState == State.GRANTED && !mReleaseSent;
    }

    /** The voice terminator of this press went out. */
    void onTerminatorSent() {
        if (awaitsTerminator()) {
            sendRelease();
        }
    }

    /** {@link #RELEASE_DEADLINE_MS} after key up: no terminator was reported, release anyway. */
    void onReleaseDeadline() {
        if (awaitsTerminator()) {
            sendRelease();
        }
    }

    private void sendRelease() {
        if (mReleaseSent) {
            return;
        }
        mReleaseSent = true;
        mActions.sendRelease(mRequestId);
    }

    private void maybePlayPermit() {
        if (mPermitPlayed || mKeyUp || mState != State.GRANTED || !mMicReady) {
            return;
        }
        mPermitPlayed = true;
        mActions.playPermit();
    }

    /** The MumlaPttDiag floor field: granted@&lt;ms&gt;, denied, no-answer, revoked:&lt;reason&gt;, requested. */
    String diag() {
        switch (mState) {
            case GRANTED:
                return "granted@" + mGrantedAfterMs;
            case DENIED:
                return "denied";
            case NO_ANSWER:
                return "no-answer";
            case REVOKED:
                return "revoked:" + mRevokeReason + "(granted@" + mGrantedAfterMs + ")";
            default:
                return mKeyUp ? "released-before-answer" : "requested";
        }
    }
}
