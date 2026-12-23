package se.lublin.mumla.service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Remote users talking in our channel; drives the RX LED. Written on the main thread, read on any. */
final class RemoteSpeakers {
    private final Set<Integer> mSessions = ConcurrentHashMap.newKeySet();

    /**
     * @param inOurChannel only a talk start needs it: a talk end always counts, because the user
     *                     or this radio may have changed channel since the start
     */
    void onTalkState(int session, boolean talking, boolean inOurChannel) {
        if (!talking) {
            mSessions.remove(session);
        } else if (inOurChannel) {
            mSessions.add(session);
        }
    }

    boolean isEmpty() {
        return mSessions.isEmpty();
    }

    void clear() {
        mSessions.clear();
    }
}
