package se.lublin.mumla.servers;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The name we ask the server for. It is optional: without one it is {@code User}, on every kind of
 * device. A name another device already has gets a number ({@code User_2}). The given name is only shown, never
 * written back to the settings.
 */
public final class LoginName {
    /** Asked for when the user gave no name; the server uses the same one. */
    public static final String DEFAULT = "User";
    /** The name older versions filled in when the user gave none. */
    private static final String OLD_DEFAULT = "Mumla_User";

    private static final String ADMIN = "SuperUser";

    private LoginName() {
    }

    /** {@code name} trimmed; empty when it is missing or the old default. */
    @NonNull
    public static String clean(@Nullable String name) {
        String trimmed = name != null ? name.trim() : "";
        return OLD_DEFAULT.equalsIgnoreCase(trimmed) ? "" : trimmed;
    }

    /** The server entry's name, else the default name from the settings, else {@link #DEFAULT}. */
    @NonNull
    public static String requested(@Nullable String serverUsername, @Nullable String defaultUsername) {
        String own = clean(serverUsername);
        if (!own.isEmpty()) return own;
        String common = clean(defaultUsername);
        return common.isEmpty() ? DEFAULT : common;
    }

    /** The name of the admin login; the server has only one of them. */
    static boolean isAdmin(@Nullable String name) {
        return name != null && ADMIN.equalsIgnoreCase(name.trim());
    }

    /** The user chose a name and the server gave another one because it is taken. */
    public static boolean renamed(@Nullable String requested, @Nullable String given) {
        String asked = clean(requested);
        return !asked.isEmpty() && !asked.equals(DEFAULT) && given != null && !isAdmin(given) && !asked.equalsIgnoreCase(given.trim());
    }

    /** What to remember so the same rename is told only once; empty when there is none. */
    @NonNull
    static String noticeKey(@Nullable String requested, @Nullable String given) {
        return renamed(requested, given) ? given : "";
    }
}
