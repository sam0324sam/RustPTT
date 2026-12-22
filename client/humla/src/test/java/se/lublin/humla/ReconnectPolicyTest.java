package se.lublin.humla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaException;

public class ReconnectPolicyTest {

    private static HumlaException reject(Mumble.Reject.RejectType type) {
        return new HumlaException(Mumble.Reject.newBuilder().setType(type).setReason("x").build());
    }

    @Test
    public void kickedByNewerLoginWaitsForUser() {
        // Retrying would kick the other device back: the two would fight over the name forever.
        HumlaException kicked = new HumlaException(Mumble.UserRemove.newBuilder()
                .setSession(3).setReason("此名稱已在其他裝置登入").build());
        assertTrue(HumlaService.needsUserAction(kicked));
    }

    @Test
    public void wrongPasswordOrNameWaitsForUser() {
        assertTrue(HumlaService.needsUserAction(reject(Mumble.Reject.RejectType.WrongServerPW)));
        assertTrue(HumlaService.needsUserAction(reject(Mumble.Reject.RejectType.WrongUserPW)));
        assertTrue(HumlaService.needsUserAction(reject(Mumble.Reject.RejectType.InvalidUsername)));
    }

    @Test
    public void transientFailuresKeepRetrying() {
        // Older servers refuse a ghost's name until it times out, so keep trying.
        assertFalse(HumlaService.needsUserAction(reject(Mumble.Reject.RejectType.UsernameInUse)));
        assertFalse(HumlaService.needsUserAction(reject(Mumble.Reject.RejectType.ServerFull)));
        assertFalse(HumlaService.needsUserAction(new HumlaException("lost",
                HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR)));
        assertFalse(HumlaService.needsUserAction(new HumlaException("timeout",
                HumlaException.HumlaDisconnectReason.PING_TIMEOUT)));
    }

    @Test
    public void backoffGrowsToTenSecondsAndStaysThere() {
        // A reclaimed server drops every radio just before it goes; each must find the rebuilt
        // one within about 10 s, not after a minute-long wait.
        int[] expected = {6000, 10000, 10000, 10000};
        int delay = 3000;
        for (int want : expected) {
            delay = HumlaService.nextReconnectDelay(delay);
            assertEquals(want, delay);
        }
    }
}
