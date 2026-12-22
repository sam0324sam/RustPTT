package se.lublin.mumla.service;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import se.lublin.humla.Constants;
import se.lublin.humla.model.Server;

/**
 * The channel to go back to on each server after a (re)connect. The app owns it (it used to live in
 * HumlaService): MumlaService saves it when the server confirms our own UserState, and auto-joins it
 * {@link #AUTO_JOIN_DELAY_MS} after the connection is synchronized.
 *
 * <p>Stored in the prefs file {@value #PREFS} under {@code last_chan_<host>_<port>}, the same file
 * and key format HumlaService used, so channels saved by older versions keep working.
 */
public final class LastChannelStore {
    private static final String TAG = "LastChannelStore";

    static final String PREFS = "humla_channels";
    /** No channel saved, or no auto-join pending. */
    public static final int NONE = -1;
    /** Delay between synchronization and the auto-join. */
    public static final long AUTO_JOIN_DELAY_MS = 600;

    private final Context mContext;

    public LastChannelStore(@NonNull Context context) {
        mContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
    }

    @NonNull
    public static SharedPreferences prefs(@NonNull Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The key for one server; {@code last_chan_default} when there is none. */
    @NonNull
    public static String key(@Nullable Server server) {
        if (server == null) {
            return "last_chan_default";
        }
        return key(server.getHost(), server.getPort());
    }

    @NonNull
    static String key(String host, int port) {
        return "last_chan_" + host + "_" + port;
    }

    /** The keys a config-file default channel seeds for a server: its port, the default port and 0. */
    @NonNull
    public static String[] seedKeys(@NonNull Server server) {
        return new String[]{
                key(server.getHost(), server.getPort()),
                key(server.getHost(), Constants.DEFAULT_PORT),
                key(server.getHost(), 0)
        };
    }

    /**
     * Whether a channel may be saved.
     *
     * @param channelId         the channel we are now in (ROOT is 0)
     * @param pendingAutoJoinId the channel an auto-join is about to enter, or {@link #NONE}. While
     *                          one is pending, the server's initial placement (and echoes such as
     *                          mute/comment updates) must not overwrite it.
     */
    public static boolean shouldSave(int channelId, int pendingAutoJoinId) {
        if (channelId < 0) return false;
        return pendingAutoJoinId == NONE || channelId == pendingAutoJoinId;
    }

    /** The saved channel for {@code server}, or {@link #NONE}. */
    public int get(@Nullable Server server) {
        try {
            return prefs(mContext).getInt(key(server), NONE);
        } catch (Exception e) {
            return NONE;
        }
    }

    /** Saves {@code channelId} for {@code server} if {@link #shouldSave} allows it. */
    public void save(@Nullable Server server, int channelId, int pendingAutoJoinId) {
        if (!shouldSave(channelId, pendingAutoJoinId)) {
            return;
        }
        try {
            String key = key(server);
            prefs(mContext).edit().putInt(key, channelId).apply();
            Log.i(TAG, "Saved last active channel ID: " + channelId + " for server: " + key);
        } catch (Exception e) {
            Log.w(TAG, "Failed to save last channel", e);
        }
    }
}
