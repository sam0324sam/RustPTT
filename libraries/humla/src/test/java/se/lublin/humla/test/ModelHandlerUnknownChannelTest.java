package se.lublin.humla.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

import android.content.ContextWrapper;

import org.junit.Test;

import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.User;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.ModelHandler;
import se.lublin.humla.util.HumlaLogger;
import se.lublin.humla.util.HumlaObserver;

/** A UserState naming a channel we have no ChannelState for yet must not drop the rest of the message. */
public class ModelHandlerUnknownChannelTest {

    @Test
    public void userStateForUnknownChannelStillAppliesFieldsAndNotifies() {
        RecordingObserver observer = new RecordingObserver();
        ModelHandler handler = new ModelHandler(new ContextWrapper(null), observer,
                new NullLogger(), null, null);

        handler.messageUserState(Mumble.UserState.newBuilder()
                .setSession(7).setName("radio").build());
        assertEquals(1, observer.connected);

        handler.messageUserState(Mumble.UserState.newBuilder()
                .setSession(7).setChannelId(42).setName("radio-2").setComment("hi").build());

        User user = handler.getUser(7);
        assertEquals("radio-2", user.getName());
        assertEquals("hi", user.getComment());
        assertEquals(42, user.getChannel().getId());
        assertEquals(1, observer.updated);
        assertEquals(1, observer.joined);

        // The later ChannelState fills in the stub instead of creating a second channel.
        handler.messageChannelState(Mumble.ChannelState.newBuilder()
                .setChannelId(42).setName("Ops").build());
        IChannel channel = handler.getChannel(42);
        assertNotNull(channel);
        assertEquals("Ops", channel.getName());
        assertSame(channel, user.getChannel());
    }

    private static final class RecordingObserver extends HumlaObserver {
        int connected;
        int updated;
        int joined;

        @Override
        public void onUserConnected(IUser user) {
            connected++;
        }

        @Override
        public void onUserStateUpdated(IUser user) {
            updated++;
        }

        @Override
        public void onUserJoinedChannel(IUser user, IChannel newChannel, IChannel oldChannel) {
            joined++;
        }
    }

    private static final class NullLogger implements HumlaLogger {
        @Override
        public void logInfo(String message) {
        }

        @Override
        public void logWarning(String message) {
        }

        @Override
        public void logError(String message) {
        }
    }
}
