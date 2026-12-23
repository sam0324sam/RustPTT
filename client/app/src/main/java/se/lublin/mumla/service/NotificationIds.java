package se.lublin.mumla.service;

/**
 * Centralized notification ID registry to prevent collisions between foreground service,
 * chat message, and reconnect notifications.
 */
public final class NotificationIds {
    public static final int CONNECTION = 1;
    public static final int MESSAGE = 2;
    public static final int RECONNECT = 3;
    public static final int RENAMED = 4;

    private NotificationIds() {
    }
}
