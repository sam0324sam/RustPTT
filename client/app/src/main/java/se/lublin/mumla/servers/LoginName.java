package se.lublin.mumla.servers;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The name we ask the server for. It is optional: without one the server gives a name, and a name
 * another device already has gets a number ({@code 小明_2}). The given name is only shown, never
 * written back to the settings.
 */
public final class LoginName {
    /** The name older versions filled in when the user gave none. */
    private static final String OLD_DEFAULT = "Mumla_User";

    private LoginName() {
    }

    /** {@code name} trimmed; empty when it is missing or the old default. */
    @NonNull
    public static String clean(@Nullable String name) {
        String trimmed = name != null ? name.trim() : "";
        return OLD_DEFAULT.equalsIgnoreCase(trimmed) ? "" : trimmed;
    }

    /** The server entry's name, else the default name from the settings, else empty. */
    @NonNull
    public static String requested(@Nullable String serverUsername, @Nullable String defaultUsername) {
        String own = clean(serverUsername);
        return own.isEmpty() ? clean(defaultUsername) : own;
    }

    /** We asked for a name and the server gave another one. */
    public static boolean renamed(@Nullable String requested, @Nullable String given) {
        String asked = clean(requested);
        return !asked.isEmpty() && given != null && !asked.equalsIgnoreCase(given.trim());
    }

    /** What to remember so the same rename is told only once; empty when there is none. */
    @NonNull
    static String noticeKey(@Nullable String requested, @Nullable String given) {
        return renamed(requested, given) ? clean(requested) + "\n" + given : "";
    }
}
