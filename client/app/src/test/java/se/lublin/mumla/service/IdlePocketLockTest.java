package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class IdlePocketLockTest {
    private static final long MIN = 60_000L;

    private static long remaining(long now, long lastActivity, int minutes, boolean radio, boolean inChannel, boolean locked) {
        return IdlePocketLock.remainingMs(now, lastActivity, minutes, radio, inChannel, locked);
    }

    @Test
    public void countsDownFromTheLastKeyPress() {
        assertEquals(3 * MIN, remaining(1_000, 1_000, 3, true, true, false));
        assertEquals(MIN, remaining(1_000 + 2 * MIN, 1_000, 3, true, true, false));
    }

    @Test
    public void isDueOnceTheIdleTimeHasPassed() {
        assertEquals(0, remaining(1_000 + 3 * MIN, 1_000, 3, true, true, false));
        assertEquals(0, remaining(1_000 + 30 * MIN, 1_000, 3, true, true, false)); // e.g. after deep sleep
    }

    @Test
    public void neverRunsOffTheRadioOutsideAChannelWhenOffOrAlreadyLocked() {
        assertEquals(-1, remaining(10 * MIN, 0, 3, false, true, false));
        assertEquals(-1, remaining(10 * MIN, 0, 3, true, false, false));
        assertEquals(-1, remaining(10 * MIN, 0, 0, true, true, false));
        assertEquals(-1, remaining(10 * MIN, 0, 3, true, true, true));
    }

    @Test
    public void readsTheSettingDefensively() {
        assertEquals(3, IdlePocketLock.parseMinutes(null));
        assertEquals(3, IdlePocketLock.parseMinutes("abc"));
        assertEquals(0, IdlePocketLock.parseMinutes("0"));
        assertEquals(10, IdlePocketLock.parseMinutes("10"));
        assertEquals(0, IdlePocketLock.parseMinutes("-5"));
    }
}
