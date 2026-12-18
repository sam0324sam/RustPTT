package se.lublin.mumla.location;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import se.lublin.mumla.location.FixConverger.Decision;

public class FixConvergerTest {
    private static final int GPS = 0, LAST = 2;

    private static FixConverger.Fix fix(long t, int src, float acc) {
        return new FixConverger.Fix(t, 25.0, 121.0, acc, null, src);
    }

    @Test public void lastKnownIsImmediate() {
        FixConverger c = new FixConverger(0);
        assertEquals(Decision.DONE, c.offer(100, fix(50, LAST, 500f)));
        assertEquals(LAST, c.best().source());
    }

    @Test public void gpsWaitsUntil20m() {
        FixConverger c = new FixConverger(0);
        assertNull(c.best());
        assertEquals(Decision.KEEP_WAITING, c.offer(1000, fix(1000, GPS, 150f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(2000, fix(2000, GPS, 90f)));
        assertEquals(Decision.DONE, c.offer(3000, fix(3000, GPS, 18f)));
        assertEquals(18f, c.best().accM(), 0f);
    }

    @Test public void unusableGpsKeepsWaiting() {
        FixConverger c = new FixConverger(0);
        assertEquals(Decision.KEEP_WAITING, c.offer(1000, fix(1000, GPS, 300f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(20000, fix(20000, GPS, 300f)));
    }

    @Test public void stopsAfter3sWithoutImprovement() {
        FixConverger c = new FixConverger(0);
        assertEquals(Decision.KEEP_WAITING, c.offer(1000, fix(1000, GPS, 100f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(2000, fix(2000, GPS, 60f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(4999, fix(4999, GPS, 70f)));
        assertEquals(Decision.DONE, c.offer(5000, fix(5000, GPS, 65f)));
        assertEquals(60f, c.best().accM(), 0f);
    }

    @Test public void capsAt8sAfterFirstUsable() {
        FixConverger c = new FixConverger(0);
        assertEquals(Decision.KEEP_WAITING, c.offer(1000, fix(1000, GPS, 110f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(3000, fix(3000, GPS, 100f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(5000, fix(5000, GPS, 90f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(7000, fix(7000, GPS, 80f)));
        assertEquals(Decision.KEEP_WAITING, c.offer(8900, fix(8900, GPS, 70f)));
        assertEquals(Decision.DONE, c.offer(9000, fix(9000, GPS, 60f)));
        assertEquals(60f, c.best().accM(), 0f);
    }
}
