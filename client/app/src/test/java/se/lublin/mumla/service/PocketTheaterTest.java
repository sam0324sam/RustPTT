package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PocketTheaterTest {
    /** The device setting: what it is now, and whether writes stick. */
    private boolean setting;
    private boolean allowed = true;
    private boolean writable = true;
    private int checks;

    private final PocketTheater t = new PocketTheater(new PocketTheater.Host() {
        @Override public boolean isAllowed() { return allowed; }
        @Override public boolean write(boolean on) {
            if (writable) setting = on;
            return setting == on;
        }
        @Override public void checkReader() { checks++; }
    });

    private void lockAndAnswer() {
        t.onLocked();
        t.onReaderAnswered();
    }

    @Test
    public void onOnlyOnceTheKeyReaderAnswered() {
        t.onLocked();
        assertEquals(1, checks);
        assertFalse("the keys would be dead", setting);
        t.onReaderAnswered();
        assertTrue(setting);
        assertTrue(t.isOn());
    }

    @Test
    public void unlockingTurnsItOff() {
        lockAndAnswer();
        t.onUnlocked();
        assertFalse(setting);
        assertFalse(t.isOn());
        t.onReaderAnswered();
        assertFalse("a late answer after the unlock", setting);
    }

    @Test
    public void aLostOrSilentReaderTurnsItOffUntilItAnswersAgain() {
        lockAndAnswer();
        t.onReaderLost();
        assertFalse(setting);
        t.onReaderAnswered();
        assertTrue(setting);
        t.onScreenOff();
        t.onReaderSilent();
        assertFalse(setting);
    }

    @Test
    public void aRestartedReaderIsCheckedAgain() {
        lockAndAnswer();
        t.onReaderLost();
        t.onReaderStarted();
        assertEquals(2, checks);
        t.onReaderAnswered();
        assertTrue(setting);
    }

    @Test
    public void anAnswerInTimeMakesTheLaterTimeoutHarmless() {
        lockAndAnswer();
        t.onReaderSilent();
        assertTrue(setting);
    }

    @Test
    public void afterThePowerKeyClearedItTheNextScreenOffSetsItAgain() {
        lockAndAnswer();
        setting = false; // the firmware does this on the power key
        t.onScreenOff();
        t.onReaderAnswered();
        assertTrue(setting);
    }

    @Test
    public void theScreenGoingOffWithoutTheLockChangesNothing() {
        t.onScreenOff();
        t.onReaderAnswered();
        assertFalse(setting);
        assertEquals(0, checks);
    }

    @Test
    public void withoutThePermissionItIsNeverSet() {
        allowed = false;
        lockAndAnswer();
        assertFalse(setting);
        assertFalse(t.isOn());
        assertEquals(0, checks);
    }

    @Test
    public void aWriteThatDoesNotStickCountsAsOff() {
        writable = false;
        lockAndAnswer();
        assertFalse(t.isOn());
    }
}
