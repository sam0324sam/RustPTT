package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;
import se.lublin.mumla.R;
import se.lublin.mumla.app.ConnectionErrorPresenter.Action;
import se.lublin.mumla.app.ConnectionErrorPresenter.DialogSpec;
import se.lublin.mumla.service.DisconnectInfo;

public class ConnectionErrorPresenterTest {

    @Test
    public void closingTheReconnectDialogKeepsReconnecting() {
        HumlaException e = new HumlaException("lost", new IOException("reset"),
                HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
        DialogSpec spec = ConnectionErrorPresenter.present(DisconnectInfo.from(e, true), true);
        assertEquals(R.string.connectionRefused, spec.title);
        assertEquals("reset", spec.reconnectDetail);
        assertEquals(Action.KEEP_RECONNECTING, spec.positive);
        assertEquals(R.string.keep_reconnecting, spec.positiveLabel);
        assertEquals(Action.CONFIRM_CANCEL_RECONNECT, spec.negative);
        assertEquals(R.string.stop_reconnecting, spec.negativeLabel);
    }

    @Test
    public void cancellingTheReconnectAsksOnceMore() {
        DialogSpec spec = ConnectionErrorPresenter.confirmCancelReconnect("sure?");
        assertEquals("sure?", spec.message);
        assertNull(spec.reconnectDetail);
        assertEquals(Action.KEEP_RECONNECTING, spec.positive);
        assertEquals(Action.CANCEL_RECONNECT, spec.negative);
        assertEquals(R.string.stop_reconnecting, spec.negativeLabel);
    }

    /** Both buttons must fit side by side on the radio's 200 px screen (a CJK character is two wide). */
    @Test
    public void reconnectButtonLabelsFitTheSmallScreen() throws IOException {
        for (String dir : new String[]{"values", "values-zh-rTW"}) {
            String xml = new String(Files.readAllBytes(Paths.get("src/main/res", dir, "strings.xml")),
                    StandardCharsets.UTF_8);
            int width = labelWidth(xml, "keep_reconnecting") + labelWidth(xml, "stop_reconnecting");
            assertTrue(dir + ": " + width, width <= 16);
        }
    }

    private static int labelWidth(String xml, String name) {
        Matcher m = Pattern.compile("<string name=\"" + name + "\">([^<]+)</string>").matcher(xml);
        assertTrue(name, m.find());
        return m.group(1).codePoints().map(c -> c < 0x2E80 ? 1 : 2).sum();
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
