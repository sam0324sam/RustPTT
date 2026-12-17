package se.lublin.humla.util;

/**
 * Decides whether a channel id may be stored as the "last channel" to restore on reconnect.
 */
public final class LastChannelPolicy {
    /** No auto-join pending / nothing saved. */
    public static final int NONE = -1;

    private LastChannelPolicy() {
    }

    /**
     * @param channelId          the channel the user is now in (ROOT is 0)
     * @param pendingAutoJoinId  the channel an auto-join is about to enter, or {@link #NONE}.
     *                           While one is pending, the server's initial placement (and
     *                           echoes such as mute/comment updates) must not overwrite it.
     */
    public static boolean shouldSave(int channelId, int pendingAutoJoinId) {
        if (channelId < 0) return false;
        return pendingAutoJoinId == NONE || channelId == pendingAutoJoinId;
    }
}
