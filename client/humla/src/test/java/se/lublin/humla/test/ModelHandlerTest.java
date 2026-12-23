package se.lublin.humla.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.ByteString;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import se.lublin.humla.R;
import se.lublin.humla.model.Channel;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.model.User;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.ModelHandler;
import se.lublin.humla.util.HumlaLogger;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.MessageFormatter;

/** Channel and user model updates, on the JVM (no Android). */
public class ModelHandlerTest {

    private final Recorder rec = new Recorder();
    private final ModelHandler handler = new ModelHandler(
            (id, args) -> id + Arrays.toString(args), (tag, message) -> rec.debug.add(message),
            rec, rec, user -> rec.events.add("talk ended " + user.getName() + " " + user.getTalkState()));

    private static String hl(String name) {
        return MessageFormatter.highlightString(name);
    }

    private void channel(int id, int parent, String name) {
        handler.messageChannelState(Mumble.ChannelState.newBuilder()
                .setChannelId(id).setParent(parent).setName(name).build());
    }

    private void user(int session, int channel, String name) {
        handler.messageUserState(Mumble.UserState.newBuilder()
                .setSession(session).setName(name).setChannelId(channel).build());
    }

    @Test
    public void channelStateAddsThenUpdatesAndLinksToTheParent() {
        handler.messageChannelState(Mumble.ChannelState.newBuilder().setChannelId(0).setName("Root").build());
        channel(5, 0, "Ops");
        assertEquals(List.of("added Root", "added Ops"), rec.events);

        Channel ops = handler.getChannel(5);
        assertSame(handler.getChannel(0), ops.getParent());
        assertTrue(handler.getChannel(0).getSubchannels().contains(ops));

        handler.messageChannelState(Mumble.ChannelState.newBuilder().setChannelId(5)
                .setDescriptionHash(ByteString.copyFromUtf8("h")).build());
        assertEquals("Ops", ops.getName());
        assertNull(ops.getDescription());
        assertEquals("updated Ops", rec.events.get(2));
    }

    @Test
    public void channelStateWithoutIdIsIgnored() {
        handler.messageChannelState(Mumble.ChannelState.newBuilder().setName("x").build());
        assertTrue(handler.getChannels().isEmpty());
        assertTrue(rec.events.isEmpty());
    }

    @Test
    public void removingATalkerEndsItsTalkButNotAnotherTalkers() {
        channel(0, 0, "Root");
        user(7, 0, "Ann");
        user(8, 0, "Bob");
        User ann = handler.getUser(7);
        User bob = handler.getUser(8);
        ann.setTalkState(TalkState.TALKING);
        bob.setTalkState(TalkState.TALKING);
        rec.events.clear();
        handler.messageUserRemove(Mumble.UserRemove.newBuilder().setSession(7).build());
        assertEquals("talk ended Ann PASSIVE", rec.events.get(0));
        assertEquals(TalkState.TALKING, bob.getTalkState());
        assertFalse(rec.events.toString().contains("talk ended Bob"));
    }

    @Test
    public void removingASilentUserReportsNoTalkEnd() {
        channel(0, 0, "Root");
        user(7, 0, "Ann");
        rec.events.clear();
        handler.messageUserRemove(Mumble.UserRemove.newBuilder().setSession(7).build());
        assertFalse(rec.events.toString().contains("talk ended"));
    }

    @Test
    public void channelRemoveDetachesTheChannelButNeverTheRoot() {
        channel(0, 0, "Root");
        channel(5, 0, "Ops");
        handler.messageChannelRemove(Mumble.ChannelRemove.newBuilder().setChannelId(0).build());
        assertNotNull(handler.getChannel(0));
        handler.messageChannelRemove(Mumble.ChannelRemove.newBuilder().setChannelId(5).build());
        assertNull(handler.getChannel(5));
        assertFalse(handler.getChannel(0).getSubchannels().contains(handler.getChannel(5)));
        assertEquals("removed Ops", rec.events.get(rec.events.size() - 1));
    }

    @Test
    public void rootPermissionsBecomeTheServerPermissions() {
        channel(0, 0, "Root");
        handler.messagePermissionQuery(Mumble.PermissionQuery.newBuilder().setChannelId(0).setPermissions(0x40).build());
        assertEquals(0x40, handler.getPermissions());
        assertEquals(0x40, handler.getChannel(0).getPermissions());
    }

    @Test
    public void aNewUserStartsInRootAndIsAnnounced() {
        handler.messageUserState(Mumble.UserState.newBuilder().setSession(3).setName("radio").build());
        User u = handler.getUser(3);
        assertEquals(0, u.getChannel().getId()); // a stub root until its ChannelState arrives
        assertEquals(List.of("info " + R.string.chat_notify_connected + "[" + hl("radio") + "]"), rec.chat);
        assertEquals("connected radio", rec.events.get(0));
    }

    @Test
    public void userStateWithoutNameForAnUnknownSessionIsIgnored() {
        handler.messageUserState(Mumble.UserState.newBuilder().setSession(3).setMute(true).build());
        assertNull(handler.getUser(3));
        assertTrue(rec.events.isEmpty());
    }

    @Test
    public void selfMuteIsReportedWithoutArguments() {
        channel(0, 0, "Root");
        handler.messageServerSync(Mumble.ServerSync.newBuilder().setSession(1).setWelcomeText("hi").build());
        user(1, 0, "me");
        rec.chat.clear();
        handler.messageUserState(Mumble.UserState.newBuilder().setSession(1).setSelfMute(true).build());
        assertTrue(handler.getUser(1).isSelfMuted());
        assertEquals(List.of("info " + R.string.chat_notify_muted + "[]"), rec.chat);
    }

    @Test
    public void anotherUserJoiningOurChannelIsReportedWithTheActor() {
        channel(0, 0, "Root");
        channel(5, 0, "Ops");
        handler.messageServerSync(Mumble.ServerSync.newBuilder().setSession(1).build());
        user(1, 5, "me");
        user(2, 0, "radio");
        rec.chat.clear();
        handler.messageUserState(Mumble.UserState.newBuilder().setSession(2).setChannelId(5).setActor(1).build());
        assertEquals(5, handler.getUser(2).getChannel().getId());
        assertEquals(List.of("info " + R.string.chat_notify_user_joined_channel_by
                + "[" + hl("radio") + ", " + hl("Root") + ", " + hl("me") + "]"), rec.chat);
        assertEquals("joined radio Root->Ops", rec.events.get(rec.events.size() - 1));
    }

    @Test
    public void unknownChannelGetsAStubAndADebugLine() {
        user(2, 42, "radio");
        assertEquals(42, handler.getUser(2).getChannel().getId());
        assertEquals(List.of("UserState for unknown channel 42, using a stub"), rec.debug);
    }

    @Test
    public void userRemoveOfSelfIsAKickWarning() {
        handler.messageServerSync(Mumble.ServerSync.newBuilder().setSession(1).build());
        user(1, 0, "me");
        user(9, 0, "admin");
        rec.chat.clear();
        handler.messageUserRemove(Mumble.UserRemove.newBuilder().setSession(1).setActor(9).setReason("bye").build());
        assertEquals(List.of("warn " + R.string.chat_notify_kick_self + "[" + hl("admin") + ", bye]"), rec.chat);
        assertNull(handler.getUser(1));
        assertEquals("removed me bye", rec.events.get(rec.events.size() - 1));
    }

    @Test
    public void permissionDeniedMapsTheType() {
        handler.messagePermissionDenied(Mumble.PermissionDenied.newBuilder()
                .setType(Mumble.PermissionDenied.DenyType.ChannelFull).build());
        handler.messagePermissionDenied(Mumble.PermissionDenied.newBuilder()
                .setType(Mumble.PermissionDenied.DenyType.Permission).setReason("nope").build());
        assertEquals(List.of("denied " + R.string.deny_reason_channel_full + "[]",
                "denied " + R.string.deny_reason_other + "[nope]"), rec.events);
    }

    /** Observer + chat logger that records what the model reported. */
    private static final class Recorder extends HumlaObserver implements HumlaLogger {
        final List<String> events = new ArrayList<>();
        final List<String> chat = new ArrayList<>();
        final List<String> debug = new ArrayList<>();

        @Override
        public void onChannelAdded(IChannel channel) {
            events.add("added " + channel.getName());
        }

        @Override
        public void onChannelStateUpdated(IChannel channel) {
            events.add("updated " + channel.getName());
        }

        @Override
        public void onChannelRemoved(IChannel channel) {
            events.add("removed " + channel.getName());
        }

        @Override
        public void onUserConnected(IUser user) {
            events.add("connected " + user.getName());
        }

        @Override
        public void onUserJoinedChannel(IUser user, IChannel newChannel, IChannel oldChannel) {
            events.add("joined " + user.getName() + " " + oldChannel.getName() + "->" + newChannel.getName());
        }

        @Override
        public void onUserRemoved(IUser user, String reason) {
            events.add("removed " + user.getName() + " " + reason);
        }

        @Override
        public void onPermissionDenied(String reason) {
            events.add("denied " + reason);
        }

        @Override
        public void onMessageLogged(se.lublin.humla.model.IMessage message) {
            events.add("message " + message.getActorName() + ": " + message.getMessage());
        }

        @Override
        public void logInfo(String message) {
            chat.add("info " + message);
        }

        @Override
        public void logWarning(String message) {
            chat.add("warn " + message);
        }

        @Override
        public void logError(String message) {
            chat.add("error " + message);
        }
    }
}
