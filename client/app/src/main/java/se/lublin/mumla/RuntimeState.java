package se.lublin.mumla;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.preference.PreferenceManager;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * State the app writes while it runs (last server, "user disconnected", the one-time background
 * location request, the cached user name for logs). It lives in its own prefs file, so writing it
 * does not wake the listeners that watch the user's settings, and {@link Settings} keeps the
 * user's settings only.
 */
public final class RuntimeState {
    @VisibleForTesting
    static final String FILE = "runtime_state";
    private static final String KEY_MIGRATED = "migrated_from_default_prefs_v1";

    static final String KEY_LAST_SERVER = "lastServerId";
    static final String KEY_USER_DISCONNECTED = "userDisconnected";
    static final String KEY_BACKGROUND_LOCATION_ASKED = "background_location_asked";
    static final String KEY_CACHED_USERNAME = "cached_log_username";

    /** Keys moved here from the default prefs; {@link Settings#LEGACY_KEYS} removes them there. */
    static final String[] MOVED_KEYS = {KEY_LAST_SERVER, KEY_USER_DISCONNECTED,
            KEY_BACKGROUND_LOCATION_ASKED, KEY_CACHED_USERNAME};

    private static volatile RuntimeState sInstance;

    private final SharedPreferences mPrefs;

    @NonNull
    public static RuntimeState getInstance(@NonNull Context context) {
        RuntimeState inst = sInstance;
        if (inst == null) {
            synchronized (RuntimeState.class) {
                inst = sInstance;
                if (inst == null) {
                    Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
                    SharedPreferences prefs = app.getSharedPreferences(FILE, Context.MODE_PRIVATE);
                    migrateOnce(PreferenceManager.getDefaultSharedPreferences(app), prefs);
                    inst = new RuntimeState(prefs);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    private RuntimeState(SharedPreferences prefs) {
        mPrefs = prefs;
    }

    /**
     * Copies the moved keys out of the default prefs, once. Must run before {@link Settings} removes
     * them as legacy keys, so {@link Settings#getInstance} calls {@link #getInstance} first.
     */
    private static void migrateOnce(SharedPreferences from, SharedPreferences to) {
        if (to.getBoolean(KEY_MIGRATED, false)) {
            return;
        }
        SharedPreferences.Editor editor = to.edit();
        for (Map.Entry<String, Object> e : valuesToMigrate(from.getAll(), to.getAll()).entrySet()) {
            Object v = e.getValue();
            if (v instanceof Long) {
                editor.putLong(e.getKey(), (Long) v);
            } else if (v instanceof Boolean) {
                editor.putBoolean(e.getKey(), (Boolean) v);
            } else if (v instanceof String) {
                editor.putString(e.getKey(), (String) v);
            }
        }
        editor.putBoolean(KEY_MIGRATED, true).commit();  // commit: Settings removes the old keys next
    }

    /** The moved keys found in {@code old} that {@code current} does not have yet. */
    @VisibleForTesting
    @NonNull
    static Map<String, Object> valuesToMigrate(@Nullable Map<String, ?> old, @Nullable Map<String, ?> current) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (old == null) {
            return out;
        }
        for (String key : MOVED_KEYS) {
            Object v = old.get(key);
            if (v != null && (current == null || !current.containsKey(key))) {
                out.put(key, v);
            }
        }
        return out;
    }

    public long getLastServer() {
        return mPrefs.getLong(KEY_LAST_SERVER, -1);
    }

    public void setLastServer(long serverId) {
        mPrefs.edit().putLong(KEY_LAST_SERVER, serverId).apply();
    }

    /** The user disconnected by hand; a restarted app must not connect on its own until they connect again. */
    public boolean isUserDisconnected() {
        return mPrefs.getBoolean(KEY_USER_DISCONNECTED, false);
    }

    public void setUserDisconnected(boolean disconnected) {
        mPrefs.edit().putBoolean(KEY_USER_DISCONNECTED, disconnected).apply();
    }

    /** The one-time ACCESS_BACKGROUND_LOCATION request (Android 10+) has been shown. */
    public boolean isBackgroundLocationAsked() {
        return mPrefs.getBoolean(KEY_BACKGROUND_LOCATION_ASKED, false);
    }

    public void setBackgroundLocationAsked() {
        mPrefs.edit().putBoolean(KEY_BACKGROUND_LOCATION_ASKED, true).apply();
    }

    @NonNull
    public String getCachedUsername() {
        String cached = mPrefs.getString(KEY_CACHED_USERNAME, "");
        return cached != null ? cached.trim() : "";
    }

    public void setCachedUsername(@Nullable String username) {
        if (username == null || username.trim().isEmpty()) {
            return;
        }
        String trimmed = username.trim();
        if (!trimmed.equals(getCachedUsername())) {
            mPrefs.edit().putString(KEY_CACHED_USERNAME, trimmed).apply();
        }
    }
}
