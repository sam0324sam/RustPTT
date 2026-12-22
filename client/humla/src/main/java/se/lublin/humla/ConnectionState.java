package se.lublin.humla;

/**
 * The current connection state of the service.
 */
public enum ConnectionState {
    /**
     * The default state of Humla, before connection to a server and after graceful/expected
     * disconnection from a server.
     */
    DISCONNECTED,
    /**
     * A connection to the server is currently in progress.
     */
    CONNECTING,
    /**
     * Humla has received all data necessary for normal protocol communication with the server.
     */
    CONNECTED,
    /**
     * The connection was lost due to either a kick/ban or socket I/O error.
     * Humla may be reconnecting in this state.
     * @see HumlaService#isReconnecting()
     * @see HumlaService#cancelReconnect()
     */
    CONNECTION_LOST
}
