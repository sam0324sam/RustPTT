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
    private int screenOffs;

    private final PocketTheater t = new PocketTheater(new PocketTheater.Host() {
        @Override public boolean isAllowed() { return allowed; }
        @Override public boolean write(boolean on) {
            if (writable) setting = on;
            return setting == on;
        }
        @Override public void checkReader() { checks++; }
        @Override public void turnScreenOff() { screenOffs++; }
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

    /** What the power key does: the system lights the screen and clears the setting. */
    private void powerKey() {
        setting = false;
        t.onScreenOn();
    }

    @Test
    public void thePowerKeyDoesNotKeepTheLockedScreenLit() {
        lockAndAnswer();
        assertEquals("locking itself leaves the screen alone", 0, screenOffs);
        powerKey();
        assertEquals("not before the key reader answered", 0, screenOffs);
        t.onReaderAnswered();
        assertEquals(1, screenOffs);
        assertTrue(setting);
        t.onScreenOff();
        t.onReaderAnswered();
        assertEquals("once for each time it lit up", 1, screenOffs);
        powerKey();
        t.onReaderAnswered();
        assertEquals("every time", 2, screenOffs);
    }

    @Test
    public void withoutTheKeyReaderThePowerKeyIsTheWayOut() {
        lockAndAnswer();
        powerKey();
        t.onReaderSilent();
        assertFalse(setting);
        t.onReaderAnswered();
        assertEquals("it works again, but the screen is in use", 0, screenOffs);

        powerKey();
        t.onReaderLost();
        t.onReaderAnswered();
        assertEquals(0, screenOffs);
    }

    @Test
    public void theScreenStaysLitWhenNotLockedOrNotAllowed() {
        t.onScreenOn();
        t.onReaderAnswered();
        lockAndAnswer();
        powerKey();
        t.onUnlocked();
        t.onReaderAnswered();
        assertEquals("unlocked", 0, screenOffs);

        allowed = false;
        t.onLocked();
        t.onScreenOn();
        t.onReaderAnswered();
        assertEquals("the keys light the screen on this device", 0, screenOffs);
    }

    @Test
    public void theScreenStaysLitWhenTheSettingDoesNotStick() {
        lockAndAnswer();
        powerKey();
        writable = false;
        t.onReaderAnswered();
        assertEquals(0, screenOffs);
    }
}
