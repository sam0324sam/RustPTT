package se.lublin.mumla.service;

import androidx.annotation.Nullable;

import java.util.function.Consumer;
import java.util.function.Function;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.mumla.channel.ChannelAdmin;

/**
 * The UI's one way into the live Humla session. Every call checks the connection and swallows
 * the "disconnected in between" exceptions, returning false / -1 / null instead, so screens do
 * not repeat isConnected() + try/catch around HumlaSession().
 */
public final class SessionGateway {
    private final IHumlaService mService;

    public SessionGateway(@Nullable IHumlaService service) {
        mService = service;
    }

    /** The service's gateway when it has one, otherwise a wrapper (null service = disconnected). */
    public static SessionGateway of(@Nullable IHumlaService service) {
        if (service instanceof IMumlaService) {
            return ((IMumlaService) service).getSessionGateway();
        }
        return new SessionGateway(service);
    }

    public boolean isConnected() {
        return mService != null && mService.isConnected();
    }

    /** Reads from the session, or returns {@code fallback} when disconnected. */
    public <T> T query(Function<IHumlaSession, T> read, T fallback) {
        if (!isConnected()) {
            return fallback;
        }
        try {
            return read.apply(mService.HumlaSession());
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            return fallback;
        }
    }

    /** Runs an action on the session; false when disconnected. */
    public boolean run(Consumer<IHumlaSession> action) {
        if (!isConnected()) {
            return false;
        }
        try {
            action.accept(mService.HumlaSession());
            return true;
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            return false;
        }
    }

    /** Our session id, or -1 when disconnected. */
    public int selfSessionId() {
        return query(IHumlaSession::getSessionId, -1);
    }

    /** True while we are transmitting; false when disconnected. */
    public boolean isTalking() {
        return query(IHumlaSession::isTalking, false);
    }

    @Nullable
    public IUser selfUser() {
        return query(IHumlaSession::getSessionUser, null);
    }

    @Nullable
    public IChannel selfChannel() {
        return query(IHumlaSession::getSessionChannel, null);
    }

    @Nullable
    public IChannel channel(int channelId) {
        return query(s -> s.getChannel(channelId), null);
    }

    @Nullable
    public IChannel rootChannel() {
        return query(IHumlaSession::getRootChannel, null);
    }

    public boolean join(int channelId) {
        return run(s -> s.joinChannel(channelId));
    }

    public boolean moveUser(int session, int channelId) {
        return run(s -> s.moveUserToChannel(session, channelId));
    }

    public boolean createChannel(int parentId, String name) {
        return run(s -> s.createChannel(parentId, name, "", 0, false));
    }

    public boolean removeChannel(int channelId) {
        return run(s -> s.removeChannel(channelId));
    }

    public boolean requestPermissions(int channelId) {
        return run(s -> s.requestPermissions(channelId));
    }

    /** What we may do in {@code channel} (see {@link ChannelAdmin#resolvePermissions}); 0 when disconnected. */
    public int effectivePermissions(IChannel channel) {
        return query(s -> {
            IUser self = s.getSessionUser();
            return ChannelAdmin.resolvePermissions(channel.getId(), s.getPermissions(),
                    channel.getPermissions(), self != null ? self.getUserId() : -1);
        }, 0);
    }
}
