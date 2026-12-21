package se.lublin.mumla.channel;

import androidx.annotation.WorkerThread;

import se.lublin.mumla.db.UserPrefsStore;

/** Remembers a user's local mute and ignore per saved server, so the next connection restores them. */
final class LocalUserStateSaver {
    private LocalUserStateSaver() {
    }

    /** Only registered users (id >= 0) on a saved server can be remembered. */
    static boolean shouldSave(boolean serverSaved, int userId) {
        return serverSaved && userId >= 0;
    }

    @WorkerThread
    static void save(UserPrefsStore store, long serverId, int userId, boolean localMuted, boolean localIgnored) {
        if (localMuted) {
            store.addLocalMutedUser(serverId, userId);
        } else {
            store.removeLocalMutedUser(serverId, userId);
        }
        if (localIgnored) {
            store.addLocalIgnoredUser(serverId, userId);
        } else {
            store.removeLocalIgnoredUser(serverId, userId);
        }
    }
}
