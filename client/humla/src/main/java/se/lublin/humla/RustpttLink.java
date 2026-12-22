package se.lublin.humla;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.google.protobuf.MessageLite;

import se.lublin.humla.net.HumlaConnection;
import se.lublin.humla.net.HumlaTCPMessageType;
import se.lublin.humla.net.RustpttPingPayloadProvider;
import se.lublin.humla.protocol.HumlaTCPMessageListener;

/**
 * The app's way onto the RustPTT side channel of the connection (OTA, logs, location, the heartbeat
 * payload), instead of reaching into {@link HumlaConnection}. Providers, listeners and handlers set
 * here are applied by {@link HumlaService} to the current connection and to every new one
 * (each reconnect builds a new connection), before it connects.
 */
public interface RustpttLink {
    /** Sends {@code message} on a synchronized connection; false when there is none. */
    boolean send(@NotNull MessageLite message, @NotNull HumlaTCPMessageType type);

    /**
     * Sends a floor message once more over UDP (in addition to its TCP copy), whatever the voice
     * path; false when the connection is not synchronized or has no UDP engine.
     */
    boolean sendFloorDatagram(@NotNull se.lublin.humla.protobuf.Mumble.RustpttFloor message);

    /** Sends a TCP ping (with its heartbeat payload) now; nothing when not connected. */
    void requestHeartbeatNow();

    /** The payload attached to each TCP ping (health, location). */
    void setPingPayloadProvider(@Nullable RustpttPingPayloadProvider provider);

    /** Told when the next heartbeat is expected. */
    void setHeartbeatListener(@Nullable HumlaConnection.HeartbeatListener listener);

    /** Receives TCP messages on every connection. */
    void addMessageHandler(@NotNull HumlaTCPMessageListener handler);
}
