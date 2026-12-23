package se.lublin.mumla.db;

import androidx.annotation.WorkerThread;

import java.util.List;

import se.lublin.humla.model.Server;

/** Saved servers. Disk I/O: call off the main thread. */
public interface ServerStore {
    /** Server added by hand by the user. Never touched by the config file sync. */
    int SOURCE_MANUAL = 0;
    /** Server delivered by mumla_config.json. The only kind the config file sync may change. */
    int SOURCE_PRESET = 1;

    /** All servers, regardless of source. */
    @WorkerThread
    List<Server> getServers();

    /** Servers of the given source ({@link #SOURCE_MANUAL} or {@link #SOURCE_PRESET}). */
    @WorkerThread
    List<Server> getServers(int source);

    /** Adds a manual server; same as {@code addServer(server, SOURCE_MANUAL)}. */
    @WorkerThread
    default void addServer(Server server) {
        addServer(server, SOURCE_MANUAL);
    }

    @WorkerThread
    void addServer(Server server, int source);

    @WorkerThread
    void updateServer(Server server);

    /** Changes only the password of the saved server {@code id}; nothing when there is none. */
    @WorkerThread
    default void updatePassword(long id, String password) {
        for (Server server : getServers()) {
            if (server.getId() == id) {
                server.setPassword(password);
                updateServer(server);
                return;
            }
        }
    }

    @WorkerThread
    void removeServer(Server server);

    /**
     * Executes a batch of database mutations atomically when supported by the backing store.
     */
    @WorkerThread
    default void runInTransaction(Runnable action) {
        action.run();
    }
}
