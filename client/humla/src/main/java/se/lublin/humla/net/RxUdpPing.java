package se.lublin.humla.net;

import java.util.HashMap;
import java.util.Map;

/**
 * Which remote sessions are talking, so a receiver keeps pinging UDP while their voice plays.
 * The server relays voice to a receiver over UDP only with a datagram from it in the last 5 s;
 * a 1 s ping keeps that proof fresh for the whole spurt. A session talking longer than
 * {@link #MAX_TALK_MS} (a stuck talk state) stops counting, so pings never run forever.
 */
final class RxUdpPing {
    static final long INTERVAL_MS = 1000L;
    static final long MAX_TALK_MS = 70_000L;

    private final Map<Integer, Long> mTalkingSince = new HashMap<>();

    /** Records a talk state change; returns whether any session is talking afterwards. */
    synchronized boolean onTalkState(int session, boolean talking, long nowMs) {
        if (talking) {
            if (!mTalkingSince.containsKey(session)) {
                mTalkingSince.put(session, nowMs);
            }
        } else {
            mTalkingSince.remove(session);
        }
        return !mTalkingSince.isEmpty();
    }

    /** Whether a ping is due now: some session talks, for no longer than {@link #MAX_TALK_MS}. */
    synchronized boolean active(long nowMs) {
        mTalkingSince.values().removeIf(since -> nowMs - since > MAX_TALK_MS);
        return !mTalkingSince.isEmpty();
    }

    synchronized void reset() {
        mTalkingSince.clear();
    }
}
