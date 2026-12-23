package se.lublin.humla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.ReconnectGate.Press;

public class ReconnectGateTest {
    private final ReconnectGate gate = new ReconnectGate();

    private Press press(boolean reconnecting, ConnectionState state) {
        return gate.onPress(true, reconnecting, state);
    }

    @Test
    public void pressDuringTheWaitRetriesNow() {
        assertEquals(Press.RETRY_NOW, press(true, ConnectionState.CONNECTION_LOST));
        assertEquals(Press.RETRY_AFTER_ATTEMPT, press(false, ConnectionState.CONNECTING));
    }

    /** Still connected as far as the app knows: a healthy link must survive the press. */
    @Test
    public void pressWhileConnectedChecksTheLink() {
        assertEquals(Press.CHECK_LINK, press(false, ConnectionState.CONNECTED));
        assertEquals(Press.NONE, gate.onPress(false, false, ConnectionState.CONNECTED));
    }

    @Test
    public void pressResumesACancelledReconnect() {
        gate.onCancelled(true, ConnectionState.CONNECTION_LOST);
        assertTrue(gate.isPaused());
        assertEquals(Press.RESUME, press(false, ConnectionState.CONNECTION_LOST));
    }

    /** Cancelled while a retry was under way: that attempt is ended, and a press starts another. */
    @Test
    public void pressResumesAReconnectCancelledDuringAnAttempt() {
        gate.onAttempt(true);
        assertTrue(gate.isRetryAttempt(ConnectionState.CONNECTING));
        gate.onCancelled(false, ConnectionState.CONNECTING);
        assertEquals(Press.RESUME, press(false, ConnectionState.CONNECTING));
        assertEquals(Press.RESUME, press(false, ConnectionState.DISCONNECTED));
    }

    /** Kicked by the same name elsewhere: a press must not kick that device back. */
    @Test
    public void pressNeverRevivesAKickOrARefusal() {
        gate.onCancelled(true, ConnectionState.CONNECTION_LOST);
        gate.onAttempt(true);
        gate.onStopped();
        assertEquals(Press.NONE, press(false, ConnectionState.CONNECTION_LOST));
        // Nothing was reconnecting, so there is nothing to cancel, and nothing to resume.
        gate.onCancelled(false, ConnectionState.CONNECTION_LOST);
        assertEquals(Press.NONE, press(false, ConnectionState.CONNECTION_LOST));
    }

    @Test
    public void pressNeverRevivesADisconnectByHand() {
        gate.onCancelled(true, ConnectionState.CONNECTION_LOST);
        gate.onStopped();
        assertFalse(gate.isPaused());
        assertEquals(Press.NONE, press(false, ConnectionState.DISCONNECTED));
    }

    /** The user's own connect is no retry: cancelling that one is a plain disconnect. */
    @Test
    public void cancellingTheUsersOwnConnectIsNotAPause() {
        gate.onAttempt(true);
        gate.onAttempt(false);
        assertFalse(gate.isRetryAttempt(ConnectionState.CONNECTING));
        gate.onCancelled(false, ConnectionState.CONNECTING);
        assertFalse(gate.isPaused());
    }

    @Test
    public void anAttemptEndsThePause() {
        gate.onCancelled(true, ConnectionState.CONNECTION_LOST);
        gate.onAttempt(true);
        assertFalse(gate.isPaused());
        assertEquals(Press.RETRY_AFTER_ATTEMPT, press(false, ConnectionState.CONNECTING));
    }

    @Test
    public void withoutAutoReconnectAPressDoesNothing() {
        assertEquals(Press.NONE, gate.onPress(false, false, ConnectionState.CONNECTION_LOST));
    }
}
