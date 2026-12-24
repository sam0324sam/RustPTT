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

    @Test
    public void aLongOutageSlowsTheRetriesToAMinute() {
        long now = 0;
        while (now < 10 * 60_000L) {
            int delay = mBackoff.nextDelayMs(IO, now);
            assertTrue(delay + " ms after " + now, delay <= 10_000);
            now += delay;
        }
        for (int want : new int[]{10_000, 20_000, 40_000, 60_000, 60_000}) {
            assertEquals(want, mBackoff.nextDelayMs(IO, now));
            now += want;
        }
        // A press or the network coming back.
        mBackoff.reset();
        assertEquals(3_000, mBackoff.nextDelayMs(IO, now));
        assertEquals(6_000, mBackoff.nextDelayMs(IO, now));
    }

    @Test
    public void anHourWithoutTheServerSlowsTheRetriesToFiveMinutes() {
        mBackoff.nextDelayMs(IO, 0);
        assertTrue(mBackoff.nextDelayMs(IO, HOUR - 1) <= 60_000);
        assertEquals(300_000, mBackoff.nextDelayMs(IO, HOUR));
        assertEquals(300_000, mBackoff.nextDelayMs(HumlaDisconnectReason.TLS_HANDSHAKE_FAILED, 2 * HOUR));
        // The server is back, but the first login does not hold: no five minutes for that.
        mBackoff.onSynchronized(2 * HOUR);
        assertTrue(mBackoff.nextDelayMs(IO, 2 * HOUR + 1_000) <= 60_000);
        // A press or the network coming back.
        mBackoff.reset();
        assertEquals(3_000, mBackoff.nextDelayMs(IO, 3 * HOUR));
    }

    @Test
    public void shortLoginsDoNotEndALongOutage() {
        mBackoff.nextDelayMs(IO, 0);
        long now = 10 * 60_000L;
        for (int want : new int[]{6_000, 12_000, 24_000, 48_000, 60_000}) {
            mBackoff.onSynchronized(now);
            now += 1_000;
            assertEquals(want, mBackoff.nextDelayMs(HumlaDisconnectReason.PING_TIMEOUT, now));
        }
    }

    @Test
    public void tlsFailureRetriesOnceAMinuteFromTheFirst() {
        ReconnectBackoff backoff = new ReconnectBackoff(new Random(1));
        for (int i = 0; i < 5; i++) {
            assertEquals(60_000, backoff.nextDelayMs(HumlaDisconnectReason.TLS_HANDSHAKE_FAILED, i * 60_000L));
        }
    }

    @Test
    public void tlsFailureDoesNotSlowDownOtherFailures() {
        ReconnectBackoff backoff = new ReconnectBackoff(new Random(1));
        assertEquals(60_000, backoff.nextDelayMs(HumlaDisconnectReason.TLS_HANDSHAKE_FAILED, 0));
        assertEquals(3_000, backoff.nextDelayMs(HumlaDisconnectReason.CONNECT_TIMEOUT, 60_000));
        assertEquals(6_000, backoff.nextDelayMs(HumlaDisconnectReason.CONNECT_TIMEOUT, 63_000));
    }
}
