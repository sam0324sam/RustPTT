package se.lublin.mumla.service;

import androidx.annotation.Nullable;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;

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
    /** KICKED: the server's reason (may be empty). RECONNECTING: the cause's message. */
    @Nullable
    public final String detail;

    private DisconnectInfo(Kind kind, @Nullable String message, @Nullable String detail) {
        this.kind = kind;
        this.message = message;
        this.detail = detail;
    }

    public static DisconnectInfo from(@Nullable HumlaException error, boolean reconnecting) {
        if (error == null) {
            return new DisconnectInfo(Kind.OTHER, null, null);
        }
        if (reconnecting) {
            Throwable cause = error.getCause();
            return new DisconnectInfo(Kind.RECONNECTING, error.getMessage(),
                    cause != null ? cause.getMessage() : null);
        }
        if (error.getReason() == HumlaException.HumlaDisconnectReason.REJECT
                && error.getReject() != null
                && (error.getReject().getType() == Mumble.Reject.RejectType.WrongUserPW
                || error.getReject().getType() == Mumble.Reject.RejectType.WrongServerPW)) {
            return new DisconnectInfo(Kind.WRONG_PASSWORD, error.getMessage(), null);
        }
        if (error.getReason() == HumlaException.HumlaDisconnectReason.USER_REMOVE) {
            Mumble.UserRemove removal = error.getUserRemove();
            return new DisconnectInfo(Kind.KICKED, error.getMessage(),
                    removal != null ? removal.getReason() : null);
        }
        return new DisconnectInfo(Kind.OTHER, error.getMessage(), null);
    }
}
