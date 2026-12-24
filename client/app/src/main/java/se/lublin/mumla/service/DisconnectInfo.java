package se.lublin.mumla.service;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;
import se.lublin.mumla.R;

/** Why the connection dropped, in app terms, so the UI does not read the protobuf messages. */
public final class DisconnectInfo {
    public enum Kind {
        /** Reconnect attempts are running. */
        RECONNECTING,
        /** The server refused the server or user password. */
        WRONG_PASSWORD,
        /** Removed by the server (e.g. the same name logged in on another device). */
        KICKED,
        OTHER
    }

    public final Kind kind;
    /** The error message, or null when there is no error. */
    @Nullable
    public final String message;
    /** The error in the user's language, or 0 when only {@link #message} tells (the server's words). */
    @StringRes
    public final int summary;
    /** KICKED: the server's reason (may be empty). */
    @Nullable
    public final String detail;

    private DisconnectInfo(Kind kind, @Nullable HumlaException error, @StringRes int summary,
                           @Nullable String detail) {
        this.kind = kind;
        this.message = error != null ? error.getMessage() : null;
        this.summary = summary;
        this.detail = detail;
    }

    /** One line for a notification. */
    @NonNull
    String text(@NonNull Context context) {
        return summary != 0 ? context.getString(summary) : message;
    }

    @StringRes
    private static int summary(@Nullable HumlaException error) {
        if (error == null || error.getMessage() == null || error.getReason() == null) {
            return R.string.unknown;
        }
        switch (error.getReason()) {
            case DNS_FAILED:
                return R.string.disconnect_host_not_found;
            case CONNECT_TIMEOUT:
                return R.string.disconnect_timed_out;
            case TLS_HANDSHAKE_FAILED:
                return R.string.disconnect_tls_failed;
            case PING_TIMEOUT:
            case NETWORK_LOST:
                return R.string.disconnect_no_response;
            case SOCKET_EOF:
                return R.string.disconnect_closed;
            case SOCKET_IO_ERROR:
            case CONNECTION_ERROR:
                return R.string.disconnect_unreachable;
            case AUDIO_FAILED:
                return R.string.disconnect_audio_failed;
            default:
                return 0;
        }
    }

    public static DisconnectInfo from(@Nullable HumlaException error, boolean reconnecting) {
        if (error == null) {
            return new DisconnectInfo(Kind.OTHER, null, summary(null), null);
        }
        if (reconnecting) {
            return new DisconnectInfo(Kind.RECONNECTING, error, summary(error), null);
        }
        if (error.getReason() == HumlaException.HumlaDisconnectReason.REJECT
                && error.getReject() != null
                && (error.getReject().getType() == Mumble.Reject.RejectType.WrongUserPW
                || error.getReject().getType() == Mumble.Reject.RejectType.WrongServerPW)) {
            return new DisconnectInfo(Kind.WRONG_PASSWORD, error, R.string.invalid_password, null);
        }
        if (error.getReason() == HumlaException.HumlaDisconnectReason.USER_REMOVE) {
            Mumble.UserRemove removal = error.getUserRemove();
            return new DisconnectInfo(Kind.KICKED, error, R.string.kicked_title,
                    removal != null ? removal.getReason() : null);
        }
        return new DisconnectInfo(Kind.OTHER, error, summary(error), null);
    }
}
