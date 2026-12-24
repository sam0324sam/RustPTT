package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.mumla.service.SleepKeyTracker.Edge;

public class LockKeyHoldTest {
    /** The timer that locks when it runs out. */
    private boolean timing;

    private final LockKeyHold h = new LockKeyHold(new LockKeyHold.Timer() {
        @Override public void start() { timing = true; }
        @Override public void cancel() { timing = false; }
    });

    @Test
    public void aShortPressWithTheScreenOffDoesNotLock() {
        h.onKeyLine(Edge.DOWN, false);
        h.onKeyLine(Edge.UP, false);
        assertFalse(timing);
        assertFalse("the firmware reports it as long a second later", h.isFirmwareLongPressReal());
    }

    @Test
    public void aLongPressWithTheScreenOffLocksByOurOwnTimer() {
        h.onKeyLine(Edge.DOWN, false);
        assertTrue(timing);
        assertFalse("not twice", h.isFirmwareLongPressReal());
    }

    @Test
    public void withTheScreenOnTheFirmwareIsRight() {
        assertTrue("no key line seen yet", h.isFirmwareLongPressReal());
        h.onKeyLine(Edge.DOWN, false);
        h.onKeyLine(Edge.UP, false);
        h.onKeyLine(Edge.NONE, true);
        assertFalse(timing);
        assertTrue(h.isFirmwareLongPressReal());
    }

    @Test
    public void aReleaseAfterTheScreenLitUpEndsThePress() {
        h.onKeyLine(Edge.DOWN, false);
        h.onKeyLine(Edge.NONE, true);
        assertFalse(timing);
    }

    @Test
    public void aLostKeyReaderEndsThePress() {
        h.onKeyLine(Edge.DOWN, false);
        h.onReaderLost();
        assertFalse(timing);
    }
}
