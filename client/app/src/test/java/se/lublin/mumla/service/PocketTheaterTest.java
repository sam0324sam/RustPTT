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
    private boolean screenOn;
    /** Requests to turn the screen off that the system still ignores. */
    private int ignoredScreenOffs;
    private int retries;
    private boolean retryPending;

    private final PocketTheater t = new PocketTheater(new PocketTheater.Host() {
        @Override public boolean isAllowed() { return allowed; }
        @Override public boolean write(boolean on) {
            if (writable) setting = on;
            return setting == on;
        }
        @Override public void checkReader() { checks++; }
        @Override public void turnScreenOff() {
            screenOffs++;
            if (ignoredScreenOffs > 0) ignoredScreenOffs--; else screenOn = false;
        }
        @Override public boolean isScreenOn() { return screenOn; }
        @Override public void retryDarken() { retries++; retryPending = true; }
        @Override public void cancelRetry() { retryPending = false; }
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

    /** The system wakes up for the power key; its broadcast is still to come. */
    private void systemWakes() {
        setting = false;
        screenOn = true;
    }

    private void runRetry() {
        assertTrue("a retry is due", retryPending);
        retryPending = false;
        t.onRetryDarken();
    }

    @Test
    public void thePowerKeyLineDarkensTheScreenWithoutTheBroadcast() {
        lockAndAnswer();
        systemWakes();
        t.onPowerKey();
        assertEquals(1, screenOffs);
        assertFalse(screenOn);
        assertTrue(setting);
        assertFalse(retryPending);
    }

    @Test
    public void aPowerKeyLineReadBeforeTheSystemWokeIsRetried() {
        lockAndAnswer();
        t.onPowerKey();
        assertEquals("a sleeping system ignores it", 0, screenOffs);
        runRetry();
        systemWakes();
        runRetry();
        assertEquals(1, screenOffs);
        assertTrue(setting);
        assertFalse(retryPending);
    }

    @Test
    public void anIgnoredScreenOffIsRepeated() {
        lockAndAnswer();
        systemWakes();
        ignoredScreenOffs = 1;
        t.onPowerKey();
        assertTrue(screenOn);
        runRetry();
        assertFalse(screenOn);
        assertFalse(retryPending);
    }

    @Test
    public void theRetriesEndWhenTheScreenNeverComesOn() {
        lockAndAnswer();
        t.onPowerKey();
        while (retryPending) {
            runRetry();
            assertTrue("no endless loop", retries < 1000);
        }
        assertEquals(0, screenOffs);
    }

    @Test
    public void theLateBroadcastStillDarkensAScreenThatIsLit() {
        lockAndAnswer();
        systemWakes();
        t.onPowerKey();
        systemWakes();
        t.onScreenOn();
        t.onReaderAnswered();
        assertEquals(2, screenOffs);
        assertFalse(screenOn);
    }

    @Test
    public void thePowerKeyLineDoesNothingWhenUnlockedOrNotKeptDark() {
        screenOn = true;
        t.onPowerKey();
        lockAndAnswer();
        t.onReaderLost();
        t.onPowerKey();
        assertEquals("no proven key reader: the lit screen is the way out", 0, screenOffs);
        assertFalse(retryPending);
    }

    @Test
    public void unlockingOrALostReaderStopsTheRetries() {
        lockAndAnswer();
        t.onPowerKey();
        t.onUnlocked();
        assertFalse(retryPending);

        lockAndAnswer();
        t.onPowerKey();
        t.onReaderLost();
        assertFalse(retryPending);

        lockAndAnswer();
        t.onPowerKey();
        t.onScreenOff();
        t.onReaderSilent();
        assertFalse(retryPending);
        screenOn = true;
        t.onRetryDarken();
        assertEquals("one already under way", 0, screenOffs);
    }

    @Test
    public void thePowerKeyLineLeavesTheScreenLitWhenTheSettingDoesNotStick() {
        lockAndAnswer();
        systemWakes();
        writable = false;
        t.onPowerKey();
        assertEquals(0, screenOffs);
        assertFalse(t.isOn());
        assertFalse(retryPending);
    }
}
