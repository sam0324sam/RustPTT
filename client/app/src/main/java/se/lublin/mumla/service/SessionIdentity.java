package se.lublin.mumla.service;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import se.lublin.mumla.Settings;
import se.lublin.mumla.servers.LoginName;

/**
 * Who this radio is right now, for log headers: the name the server gave us, else the username of the
 * server we connect to, else the default username, else "User".
 */
public final class SessionIdentity {
    public static final String FALLBACK_NAME = LoginName.DEFAULT;

    /** The running service's view of the session; null when none is running. */
    public interface Source {
        /** Our user name on the server; null unless connected. */
        @Nullable
        String selfName();

        /** The username of the server we connect (or connected) to. */
        @Nullable
        String targetUsername();
    }

    private static volatile Source sSource;

    private SessionIdentity() {
    }

    public static void setSource(@Nullable Source source) {
        sSource = source;
    }

    /** The best name available now. Never throws. */
    @NonNull
    public static String connectedUserName(@NonNull Context context) {
        Source source = sSource;
        String self = null;
        String target = null;
        if (source != null) {
            try {
                self = source.selfName();
            } catch (Exception ignored) {}
            try {
                target = source.targetUsername();
            } catch (Exception ignored) {}
        }
        return resolve(self, target, Settings.getInstance(context).getDefaultUsername());
    }

    /** First non-blank of the three, trimmed; {@link #FALLBACK_NAME} when all are blank. */
    @NonNull
    static String resolve(@Nullable String selfName, @Nullable String targetUsername,
                          @Nullable String defaultUsername) {
        for (String name : new String[]{selfName, targetUsername, defaultUsername}) {
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
        }
        return FALLBACK_NAME;
    }
}
