package se.lublin.humla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import se.lublin.humla.util.HumlaException.HumlaDisconnectReason;

public class ReconnectBackoffTest {
    private static final HumlaDisconnectReason IO = HumlaDisconnectReason.SOCKET_IO_ERROR;
    private static final long HOUR = 3_600_000L;

    private final ReconnectBackoff mBackoff = new ReconnectBackoff(new Random(1));

    private void assertFast(int delayMs) {
        assertTrue("delay " + delayMs, delayMs >= 0 && delayMs <= 500);
    }

    @Test
    public void firstRetryAfterASuddenDropIsImmediateThenTheUsualBackoff() {
        for (HumlaDisconnectReason reason : new HumlaDisconnectReason[]{
                HumlaDisconnectReason.NETWORK_LOST, HumlaDisconnectReason.SOCKET_EOF, IO}) {
            mBackoff.reset();
            mBackoff.onSynchronized(0);
            assertFast(mBackoff.nextDelayMs(reason, HOUR));
            // A reclaimed server drops every radio just before it goes; each must find the
            // rebuilt one within about 10 s, not after a minute-long wait.
            for (int want : new int[]{3_000, 6_000, 10_000, 10_000}) {
                assertEquals(want, mBackoff.nextDelayMs(IO, HOUR + 1_000));
            }
        }
    }

    @Test
    public void fastRetriesAreSpread() {
        Set<Integer> delays = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            mBackoff.reset();
            mBackoff.onSynchronized(0);
            delays.add(mBackoff.nextDelayMs(IO, HOUR));
        }
        assertTrue("only " + delays, delays.size() > 10);
    }

    @Test
    public void otherReasonsAndFailedAttemptsKeepTheThreeSeconds() {
        assertEquals("never logged in", 3_000, mBackoff.nextDelayMs(IO, 0));
        mBackoff.reset();
        mBackoff.onSynchronized(0);
        assertEquals(3_000, mBackoff.nextDelayMs(HumlaDisconnectReason.PING_TIMEOUT, HOUR));
    }

    @Test
    public void connectThenDropAtOnceIsNoTightLoop() {
        long now = 0;
        mBackoff.onSynchronized(now);
        assertFast(mBackoff.nextDelayMs(HumlaDisconnectReason.SOCKET_EOF, ++now));
        for (int want : new int[]{3_000, 6_000, 10_000, 10_000}) {
            mBackoff.onSynchronized(++now);
            assertEquals(want, mBackoff.nextDelayMs(HumlaDisconnectReason.SOCKET_EOF, ++now));
        }
        // A connection that held starts over.
        mBackoff.onSynchronized(now);
        assertFast(mBackoff.nextDelayMs(HumlaDisconnectReason.SOCKET_EOF, now + 30_000));
    }
}
