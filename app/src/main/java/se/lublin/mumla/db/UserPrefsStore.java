package se.lublin.mumla.db;

import androidx.annotation.WorkerThread;

/** Per-user local choices: seen comments. Disk I/O. */
public interface UserPrefsStore {
    @WorkerThread
    boolean isCommentSeen(String hash, byte[] commentHash);

    @WorkerThread
    void markCommentSeen(String hash, byte[] commentHash);
}
