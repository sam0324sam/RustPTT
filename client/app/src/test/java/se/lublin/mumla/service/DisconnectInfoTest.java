package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.io.IOException;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;

public class DisconnectInfoTest {

    @Test
    public void noErrorIsOther() {
        DisconnectInfo info = DisconnectInfo.from(null, false);
        assertEquals(DisconnectInfo.Kind.OTHER, info.kind);
        assertNull(info.message);
    }

    @Test
    public void reconnectingWinsAndCarriesTheCause() {
        HumlaException e = new HumlaException("lost", new IOException("reset"),
                HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
        DisconnectInfo info = DisconnectInfo.from(e, true);
        assertEquals(DisconnectInfo.Kind.RECONNECTING, info.kind);
        assertEquals("lost", info.message);
        assertEquals("reset", info.detail);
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
