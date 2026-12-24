package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;
import se.lublin.mumla.R;

public class DisconnectInfoTest {

    @Test
    public void noErrorIsOther() {
        DisconnectInfo info = DisconnectInfo.from(null, false);
        assertEquals(DisconnectInfo.Kind.OTHER, info.kind);
        assertNull(info.message);
    }

    @Test
    public void reconnectingWinsAndSaysWhyInTheUsersLanguage() {
        HumlaException e = new HumlaException("Could not resolve host",
                HumlaException.HumlaDisconnectReason.DNS_FAILED);
        DisconnectInfo info = DisconnectInfo.from(e, true);
        assertEquals(DisconnectInfo.Kind.RECONNECTING, info.kind);
        assertEquals(R.string.disconnect_host_not_found, info.summary);
    }

    /** "Username in use" and the like: only the server can say it. */
    @Test
    public void aRefusalKeepsTheServersWords() {
        DisconnectInfo info = DisconnectInfo.from(new HumlaException(Mumble.Reject.newBuilder()
                .setType(Mumble.Reject.RejectType.UsernameInUse).setReason("in use").build()), true);
        assertEquals(0, info.summary);
        assertEquals("Rejected: in use", info.message);
    }

    @Test
    public void wrongServerOrUserPasswordIsWrongPassword() {
        for (Mumble.Reject.RejectType type : new Mumble.Reject.RejectType[]{
                Mumble.Reject.RejectType.WrongServerPW, Mumble.Reject.RejectType.WrongUserPW}) {
            HumlaException e = new HumlaException(Mumble.Reject.newBuilder().setType(type).build());
            assertEquals(DisconnectInfo.Kind.WRONG_PASSWORD, DisconnectInfo.from(e, false).kind);
        }
    }

    @Test
    public void otherRejectsAreOther() {
        HumlaException e = new HumlaException(Mumble.Reject.newBuilder()
                .setType(Mumble.Reject.RejectType.ServerFull).build());
        assertEquals(DisconnectInfo.Kind.OTHER, DisconnectInfo.from(e, false).kind);
    }

    @Test
    public void userRemoveIsKickedWithTheServerReason() {
        HumlaException e = new HumlaException(Mumble.UserRemove.newBuilder()
                .setSession(1).setReason("logged in elsewhere").build());
        DisconnectInfo info = DisconnectInfo.from(e, false);
        assertEquals(DisconnectInfo.Kind.KICKED, info.kind);
        assertEquals("logged in elsewhere", info.detail);
    }
}
