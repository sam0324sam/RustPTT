package se.lublin.humla;


import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.Message;
import se.lublin.humla.model.WhisperTarget;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.util.VoiceTargetMode;

/**
 * An interface representing a live connection to the server.
 * Created by andrew on 28/02/17.
 */

public interface IHumlaSession {
    /**
     * @return the round-trip latency in microseconds (µs) for the TCP connection.
     */
    long getTCPLatency();

    /**
     * @return the round-trip latency in microseconds (µs) for the UDP connection.
     */
    long getUDPLatency();

    /**
     * @return an immutable snapshot of core network, crypto, and audio pipeline metrics.
     */
    HumlaCoreMetrics getCoreMetricsSnapshot();

    /**
     * @return the maximum bandwidth in bps for audio allowed by the server, or -1 if not set.
     */
    int getMaxBandwidth();

    /**
     * @return the current bandwidth in bps for audio sent to the server, or a negative integer
     *         if unknown (prior to connection or after disconnection).
     */
    int getCurrentBandwidth();

    /**
     * @return a user-readable string with the server's Mumble release info.
     */
    String getServerRelease();

    /**
     * @return a user-readable string with the server's OS name.
     */
    String getServerOSName();

    /**
     * @return a user-readable string with the server's OS version.
     */
    String getServerOSVersion();

    /**
     * Returns the current user's session. Set during server synchronization.
     * @return an integer identifying the current user's connection.
     */
    int getSessionId();

    /**
     * Returns the current user. Set during server synchronization.
     * @return the {@link IUser} representing the current user.
     */
    IUser getSessionUser();

    /**
     * Returns the user's current channel.
     * @return the {@link IChannel} representing the user's current channel.
     */
    IChannel getSessionChannel();

    /**
     * Retrieves the user with the given session ID.
     * @param session An integer ID identifying a user's session. See {@link IUser#getSession()}.
     * @return A user with the given session, or null if not found.
     */
    IUser getUser(int session);

    /**
     * Retrieves the channel with the given ID.
     * @param id An integer ID identifying a channel. See {@link IChannel#getId()}.
     * @return A channel with the given session, or null if not found.
     */
    IChannel getChannel(int id);

    /**
     * @return the root channel of the server.
     */
    IChannel getRootChannel();

    int getPermissions();

    int getTransmitMode();

    HumlaUDPMessageType getCodec();

    boolean usingBluetoothSco();

    void enableBluetoothSco();

    void disableBluetoothSco();

    boolean isTalking();

    void setTalkingState(boolean talking);

    void joinChannel(int channel);

    void moveUserToChannel(int session, int channel);

    void createChannel(int parent, String name, String description, int position, boolean temporary);

    void requestPermissions(int channel);

    Message sendUserTextMessage(int session, String message);

    Message sendChannelTextMessage(int channel, String message, boolean tree);

    void removeChannel(int channel);

    void setSelfMuteDeafState(boolean mute, boolean deaf);

    /**
     * Unregisters a whisper target from the server.
     * Note that Mumble only supports a maximum of 30 active voice targets at once.
     * @param target The target ID to unregister.
     */
    void unregisterWhisperTarget(byte targetId);

    /**
     * Sets the active voice target to the provided ID.<br>
     * 0: Normal speech<br>
     * 1-30: Whisper targets<br>
     * 31: Server loopback
     * @param targetId A voice target ID in the range [0, 31].
     */
    void setVoiceTargetId(byte targetId);

    /**
     * Gets the current voice target ID in use, in the range [0, 31].
     * @return The active voice target ID.
     */
    byte getVoiceTargetId();

    /**
     * Gets the current voice target mode.
     * @return The active voice target mode.
     */
    VoiceTargetMode getVoiceTargetMode();

    /**
     * Returns the current whisper target.
     * @return the set whisper target, or null if the user is not whispering.
     */
    WhisperTarget getWhisperTarget();

}
