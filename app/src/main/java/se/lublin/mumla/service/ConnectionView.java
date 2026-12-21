package se.lublin.mumla.service;

import androidx.annotation.Nullable;

import se.lublin.humla.model.HumlaCoreMetrics;

/** What the GPS beacon needs to know about the connection (MumlaService provides it). */
public interface ConnectionView {
    boolean isConnected();

    /** Logged in but without a connection (connecting, or auto-reconnecting). */
    boolean isOffline();

    /** Sends a TCP heartbeat (with the queued fixes) now. */
    void requestHeartbeatNow();

    @Nullable
    HumlaCoreMetrics coreMetrics();
}
