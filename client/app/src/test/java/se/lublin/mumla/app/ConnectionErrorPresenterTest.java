package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;
import se.lublin.mumla.R;
import se.lublin.mumla.app.ConnectionErrorPresenter.Action;
import se.lublin.mumla.app.ConnectionErrorPresenter.DialogSpec;
import se.lublin.mumla.service.DisconnectInfo;

public class ConnectionErrorPresenterTest {

    @Test
    public void reconnectingOffersCancel() {
        HumlaException e = new HumlaException("lost", new IOException("reset"),
                HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
        DialogSpec spec = ConnectionErrorPresenter.present(DisconnectInfo.from(e, true), true);
        assertEquals(R.string.connectionRefused, spec.title);
        assertEquals("reset", spec.reconnectDetail);
        assertEquals(Action.CANCEL_RECONNECT, spec.positive);
        assertNull(spec.negative);
    }

    @Test
    public void wrongPasswordAsksForIt() {
        HumlaException e = new HumlaException(Mumble.Reject.newBuilder()
                .setType(Mumble.Reject.RejectType.WrongUserPW).build());
        DialogSpec spec = ConnectionErrorPresenter.present(DisconnectInfo.from(e, false), true);
        assertEquals(R.string.invalid_password, spec.title);
        assertTrue(spec.passwordField);
        assertEquals(Action.RECONNECT_WITH_PASSWORD, spec.positive);
        assertEquals(Action.DISMISS, spec.negative);
    }

    @Test
    public void kickedShowsTheServerReason() {
        HumlaException e = new HumlaException(Mumble.UserRemove.newBuilder()
                .setSession(1).setReason("logged in elsewhere").build());
        DialogSpec spec = ConnectionErrorPresenter.present(DisconnectInfo.from(e, false), true);
        assertEquals(R.string.kicked_title, spec.title);
        assertEquals("logged in elsewhere", spec.message);
        assertEquals(Action.RECONNECT, spec.positive);
        assertEquals(Action.DISMISS, spec.negative);
    }

    @Test
    public void noErrorIsUnknown() {
        DialogSpec spec = ConnectionErrorPresenter.present(DisconnectInfo.from(null, false), false);
        assertTrue(spec.messageUnknown);
        assertFalse(spec.passwordField);
        assertEquals(android.R.string.ok, spec.positiveLabel);
        assertEquals(Action.DISMISS, spec.positive);
    }
}
