package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

public class SleepKeyTrackerTest {
    private static final int VOL_DOWN = KeyEvent.KEYCODE_F4;
    private static final int VOL_UP = KeyEvent.KEYCODE_VOLUME_UP;
    private static final int DPAD_DOWN = KeyEvent.KEYCODE_DPAD_DOWN;

    private final SleepKeyTracker t = new SleepKeyTracker();

    private void expect(SleepKeyTracker.Edge edge, int keyCode, long atMs) {
        assertEquals("key " + keyCode + " at " + atMs, edge, t.onKeyLine(keyCode, false, atMs));
    }

    @Test
    public void aDoubleClickIsTwoPresses() {
        for (int key : new int[]{VOL_UP, DPAD_DOWN}) {
            expect(SleepKeyTracker.Edge.DOWN, key, 1000);
            expect(SleepKeyTracker.Edge.UP, key, 1080);
            expect(SleepKeyTracker.Edge.DOWN, key, 1230);
            expect(SleepKeyTracker.Edge.UP, key, 1300);
        }
    }

    @Test
    public void keysPressedTogetherAreKeptApart() {
        expect(SleepKeyTracker.Edge.DOWN, VOL_UP, 1000);
        assertEquals(SleepKeyTracker.Edge.DOWN, t.onVolumeDownPressLine(1050));
        expect(SleepKeyTracker.Edge.UP, VOL_UP, 1100);
        expect(SleepKeyTracker.Edge.UP, VOL_DOWN, 1150);
    }

    @Test
    public void aLostReleaseDoesNotTurnTheNextPressIntoOne() {
        expect(SleepKeyTracker.Edge.DOWN, VOL_UP, 1000);
        expect(SleepKeyTracker.Edge.DOWN, VOL_UP, 4001);
        expect(SleepKeyTracker.Edge.DOWN, DPAD_DOWN, 5000);
        expect(SleepKeyTracker.Edge.DOWN, DPAD_DOWN, 6501);
    }

    @Test
    public void withTheScreenOnTheKeyEventsCountAndTheLogStartsAfresh() {
        expect(SleepKeyTracker.Edge.DOWN, VOL_UP, 1000);
        assertEquals(SleepKeyTracker.Edge.NONE, t.onKeyLine(VOL_UP, true, 1100));
        expect(SleepKeyTracker.Edge.DOWN, VOL_UP, 1200);
    }

    /** Its press has a line of its own: a release is never taken for one, however late or alone. */
    @Test
    public void theKeyLineOfVolumeDownIsNeverAPress() {
        expect(SleepKeyTracker.Edge.NONE, VOL_DOWN, 1000);
        assertEquals(SleepKeyTracker.Edge.DOWN, t.onVolumeDownPressLine(1000));
        expect(SleepKeyTracker.Edge.UP, VOL_DOWN, 61_000);
        expect(SleepKeyTracker.Edge.NONE, VOL_DOWN, 61_100);
    }

    /** Where nothing keeps the screen dark, the press itself lights it before the release. */
    @Test
    public void volumeDownReleasedAfterTheScreenLitUpIsReleased() {
        assertEquals(SleepKeyTracker.Edge.DOWN, t.onVolumeDownPressLine(1000));
        assertEquals(SleepKeyTracker.Edge.UP, t.onKeyLine(VOL_DOWN, true, 1100));
        assertEquals(SleepKeyTracker.Edge.NONE, t.onKeyLine(VOL_DOWN, true, 1300));
    }

    /** Held to lock with the screen on; the lock turns the screen off before the release. */
    @Test
    public void theReleaseOfTheLockingPressIsNoPress() {
        assertEquals(SleepKeyTracker.Edge.NONE, t.onKeyLine(VOL_DOWN, true, 1000));
        assertTrue(t.onVolumeDownLongPressLine(2000));
        expect(SleepKeyTracker.Edge.UP, VOL_DOWN, 5500);
        expect(SleepKeyTracker.Edge.NONE, VOL_DOWN, 7000);
    }
}
