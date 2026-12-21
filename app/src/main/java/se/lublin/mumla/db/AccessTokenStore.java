package se.lublin.mumla.db;

import androidx.annotation.WorkerThread;

import java.util.List;

/** Mumble access tokens per server. Disk I/O. */
public interface AccessTokenStore {
    @WorkerThread
    List<String> getAccessTokens(long serverId);

    @WorkerThread
    void addAccessToken(long serverId, String token);

    @WorkerThread
    void removeAccessToken(long serverId, String token);
}
