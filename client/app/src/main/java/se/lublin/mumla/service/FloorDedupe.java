package se.lublin.mumla.service;

import java.util.HashMap;
import java.util.Map;

/**
 * Drops the second copy of a floor message. The server sends every RustpttFloor on TCP and, when
 * UDP works, on UDP too, so each one can arrive twice and the copies out of order:
 * <ul>
 *   <li>GRANTED / DENIED: the first copy for a request_id wins; every later one is ignored (it
 *       must never cause a RELEASE, a second beep or a busy tone).</li>
 *   <li>TAKEN / IDLE / REVOKED: applied only if their seq is above the last one applied for that
 *       channel, so a late copy can never undo newer state. A first GRANTED counts as applied
 *       state too: a late IDLE of the previous hold must not end the new one.</li>
 * </ul>
 *
 * <p>Pure logic, used on the PTT thread only.
 */
final class FloorDedupe {
    /** Answered request_ids remembered (copies arrive within seconds; ids only grow). */
    static final int ANSWERED_KEEP = 16;

    private final int[] mAnswered = new int[ANSWERED_KEEP];
    private int mAnsweredCount;
    private int mAnsweredNext;
    private final Map<Integer, Integer> mLastSeq = new HashMap<>();

    /**
     * GRANTED or DENIED for {@code requestId}: true for the first copy (and records it), false for
     * every later one.
     */
    boolean firstAnswer(int requestId) {
        for (int i = 0; i < mAnsweredCount; i++) {
            if (mAnswered[i] == requestId) {
                return false;
            }
        }
        mAnswered[mAnsweredNext] = requestId;
        mAnsweredNext = (mAnsweredNext + 1) % ANSWERED_KEEP;
        mAnsweredCount = Math.min(mAnsweredCount + 1, ANSWERED_KEEP);
        return true;
    }

    /**
     * TAKEN, IDLE or REVOKED of {@code channel}: true if it is newer than everything applied for
     * that channel (and records its seq). A message without a seq always passes.
     */
    boolean newerState(int channel, boolean hasSeq, int seq) {
        if (!hasSeq) {
            return true;
        }
        Integer last = mLastSeq.get(channel);
        if (last != null && Integer.compareUnsigned(seq, last) <= 0) {
            return false;
        }
        mLastSeq.put(channel, seq);
        return true;
    }

    /** The first GRANTED of a request: its seq is the channel's state from now on. */
    void noteGranted(int channel, boolean hasSeq, int seq) {
        if (!hasSeq) {
            return;
        }
        Integer last = mLastSeq.get(channel);
        if (last == null || Integer.compareUnsigned(seq, last) > 0) {
            mLastSeq.put(channel, seq);
        }
    }

    /**
     * A new connection: the server may have restarted, and its seq with it. Answered request_ids
     * are kept (they only grow, also across connections).
     */
    void onConnectionReset() {
        mLastSeq.clear();
    }
}
