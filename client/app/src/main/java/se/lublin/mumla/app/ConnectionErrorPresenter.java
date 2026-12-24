package se.lublin.mumla.app;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import se.lublin.mumla.R;
import se.lublin.mumla.service.DisconnectInfo;

/**
 * What the "connection lost" dialog shows for a disconnect, as data. Pure, so the activity only
 * builds and shows it.
 */
public final class ConnectionErrorPresenter {
    private ConnectionErrorPresenter() {
    }

    /** What a dialog button does. */
    public enum Action {
        /** Close the window; auto-reconnect goes on, without windows until it ends. */
        KEEP_RECONNECTING,
        /** Ask once more ({@link #confirmCancelReconnect}); auto-reconnect goes on meanwhile. */
        CONFIRM_CANCEL_RECONNECT,
        /** Stop auto-reconnecting (a PTT press resumes it) and mark the error shown. */
        CANCEL_RECONNECT,
        /** Store the typed password on the target server and connect again. */
        RECONNECT_WITH_PASSWORD,
        /** Mark the error shown and connect to the target server again. */
        RECONNECT,
        /** Mark the error shown. */
        DISMISS
    }

    /** One dialog. Texts are resources, except the server's own message. */
    public static final class DialogSpec {
        @StringRes public final int title;
        /** The server's message (may be null). */
        @Nullable public final String message;
        /** Shown instead of {@link #message}, unless 0. */
        @StringRes public final int messageRes;
        /** Put the message into {@link R.string#attempting_reconnect}. */
        public final boolean reconnecting;
        /** Show a password field. */
        public final boolean passwordField;
        @StringRes public final int positiveLabel;
        @NonNull public final Action positive;
        /** Null: no negative button. */
        @Nullable public final Action negative;
        @StringRes public final int negativeLabel;

        DialogSpec(@StringRes int title, @Nullable String message, @StringRes int messageRes,
                   boolean reconnecting, boolean passwordField,
                   @StringRes int positiveLabel, @NonNull Action positive, @Nullable Action negative) {
            this(title, message, messageRes, reconnecting, passwordField, positiveLabel, positive,
                    negative, android.R.string.cancel);
        }

        DialogSpec(@StringRes int title, @Nullable String message, @StringRes int messageRes,
                   boolean reconnecting, boolean passwordField,
                   @StringRes int positiveLabel, @NonNull Action positive, @Nullable Action negative,
                   @StringRes int negativeLabel) {
            this.title = title;
            this.message = message;
            this.messageRes = messageRes;
            this.reconnecting = reconnecting;
            this.passwordField = passwordField;
            this.positiveLabel = positiveLabel;
            this.positive = positive;
            this.negative = negative;
            this.negativeLabel = negativeLabel;
        }
    }

    /** The second question before the reconnect is really cancelled. */
    @NonNull
    public static DialogSpec confirmCancelReconnect(@NonNull String message) {
        return new DialogSpec(R.string.cancel_reconnect, message, 0, false, false,
                R.string.keep_reconnecting, Action.KEEP_RECONNECTING,
                Action.CANCEL_RECONNECT, R.string.stop_reconnecting);
    }

    @NonNull
    public static DialogSpec present(@NonNull DisconnectInfo info) {
        switch (info.kind) {
            case RECONNECTING:
                return new DialogSpec(R.string.connectionRefused, info.message, info.summary, true, false,
                        R.string.keep_reconnecting, Action.KEEP_RECONNECTING,
                        Action.CONFIRM_CANCEL_RECONNECT, R.string.stop_reconnecting);
            case WRONG_PASSWORD:
                return new DialogSpec(R.string.invalid_password, info.message, 0, false, true,
                        R.string.reconnect, Action.RECONNECT_WITH_PASSWORD, Action.DISMISS);
            case KICKED:
                // Kicked, e.g. the same name logged in on another device. Auto-reconnect is off;
                // reconnecting here is the user's choice (it takes the name back).
                return new DialogSpec(R.string.kicked_title,
                        info.detail != null && !info.detail.isEmpty() ? info.detail : info.message,
                        0, false, false, R.string.reconnect, Action.RECONNECT, Action.DISMISS);
            default:
                return new DialogSpec(R.string.connectionRefused, info.message, info.summary,
                        false, false, android.R.string.ok, Action.DISMISS, null);
        }
    }
}
