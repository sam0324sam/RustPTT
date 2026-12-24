package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.mumla.service.SleepKeyTracker.Edge;

/** The line orders are the ones a G393 logs; with the screen off it never logs a "ptt.up". */
public class SleepKeyTrackerPttTest {
    private static final int PTT = 131;
    private static final int PTT2 = 132;
    private final SleepKeyTracker t = new SleepKeyTracker();
    private long now = 100_000;

    private boolean line(int key, boolean interactive) {
        now += 10;
        return t.onKeyLine(key, interactive, now) == Edge.UP;
    }

    private boolean down() {
        return t.onPttDown() == Edge.UP;
    }

    @Test
    public void theNextKeyLineAfterADownIsTheRelease() {
        for (int key : new int[]{PTT, PTT2}) {
            for (int i = 0; i < 20; i++) {
                assertFalse("press", line(key, false));
                assertFalse("held", down());
                now += 3_000;
                assertTrue("release " + i, line(key, false));
            }
        }
    }

    @Test
    public void aTapWhoseBothLinesComeBeforeTheDownIsAlreadyReleased() {
        line(PTT, false);
        line(PTT, false);
        assertTrue(down());
        line(PTT, false);
        assertFalse("the next press is held again", down());
        assertTrue(line(PTT, false));
    }

    @Test
    public void withTheScreenOnThePttUpIsTheRelease() {
        line(PTT, true);
        assertFalse(down());
        assertFalse(line(PTT, true));
        t.onPttUp();
        line(PTT, false);
        assertFalse("that press left nothing behind", down());
    }

    @Test
    public void theScreenMayGoOffOrOnDuringThePress() {
        line(PTT, true);
        down();
        assertTrue("went off", line(PTT, false));
        line(PTT, false);
        down();
        assertFalse("went on: ptt.up follows", line(PTT, true));
        t.onPttUp();
        assertFalse(t.onReaderLost());
    }

    @Test
    public void otherKeysDoNotRelease() {
        line(PTT, false);
        down();
        for (int key : new int[]{-1, 4, 20, 24, 134, PTT2}) assertFalse(line(key, false));
        assertTrue(line(PTT, false));
    }

    @Test
    public void aKeyLineWithoutADownDoesNotTurnALaterPressIntoATap() {
        line(PTT, false);
        line(PTT, false);
        now += 1_001;
        line(PTT, false);
        assertFalse(down());
    }

    @Test
    public void losingTheReaderReleasesAHeldPress() {
        assertFalse(t.onReaderLost());
        line(PTT, false);
        down();
        assertTrue(t.onReaderLost());
        assertFalse(t.onReaderLost());
        assertEquals("starts clean", false, line(PTT, false));
    }
}
