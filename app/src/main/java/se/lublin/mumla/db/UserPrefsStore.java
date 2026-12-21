package se.lublin.mumla.db;

import androidx.annotation.WorkerThread;

import java.util.List;

/** Per-server local choices about other users: local mute and ignore, seen comments. Disk I/O. */
public interface UserPrefsStore {
    @WorkerThread
    boolean isCommentSeen(String hash, byte[] commentHash);

    @WorkerThread
    void markCommentSeen(String hash, byte[] commentHash);

    @WorkerThread
    List<Integer> getLocalMutedUsers(long serverId);

    @WorkerThread
    void addLocalMutedUser(long serverId, int userId);

    @WorkerThread
    void removeLocalMutedUser(long serverId, int userId);

    @WorkerThread
    List<Integer> getLocalIgnoredUsers(long serverId);

    @WorkerThread
    void addLocalIgnoredUser(long serverId, int userId);

    @WorkerThread
    void removeLocalIgnoredUser(long serverId, int userId);
}
