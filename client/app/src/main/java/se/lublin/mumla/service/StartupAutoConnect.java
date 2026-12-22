package se.lublin.mumla.service;

import androidx.annotation.Nullable;

import java.util.List;

import se.lublin.humla.model.Server;

/**
 * The connect a freshly started app makes by itself. It used to live only in MumlaActivity, which
 * binds the service in onResume, so an app started with the screen dark (after a boot, an update,
 * a process kill or a config change) stayed offline until someone woke the screen. The service now
 * makes the same decision on its own; the activity, when it is on screen, still connects first.
 */
public final class StartupAutoConnect {
    /** How long the service waits before connecting by itself: a visible activity connects sooner. */
    public static final long DELAY_MS = 4_000L;

    private StartupAutoConnect() {}

    /** The last server used, if it is still in the list, else the first one; null for an empty list. */
    @Nullable
    public static Server pickTarget(@Nullable List<Server> servers, long lastServerId) {
        if (servers == null || servers.isEmpty()) {
            return null;
        }
        if (lastServerId != -1) {
            for (Server s : servers) {
                if (s != null && s.getId() == lastServerId) {
                    return s;
                }
            }
        }
        return servers.get(0);
    }

    /**
     * Connect only when auto-connect on start is on, the user did not disconnect by hand, nothing is
     * connected or connecting, and the microphone may be used (asking needs the screen).
     */
    public static boolean shouldConnect(boolean autoConnectOnStart, boolean userDisconnected,
                                        boolean idle, boolean micGranted) {
        return autoConnectOnStart && !userDisconnected && idle && micGranted;
    }
}
