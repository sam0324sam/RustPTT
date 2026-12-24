package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;

import androidx.annotation.NonNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class IdlePocketLockTest {
    private static final long MIN = 60_000L;

    private long now = 1_000;
    private int locks;
    private boolean screenActive;
    private IdlePocketLock lock;
    private Runnable timer; // the pending one, or null
    private long timerDue;

    private final BatteryMonitor.Scheduler scheduler = new BatteryMonitor.Scheduler() {
        @Override public void postDelayed(@NonNull Runnable r, long delayMs) {
            timer = r;
            timerDue = now + delayMs;
        }
        @Override public void removeCallbacks(@NonNull Runnable r) { timer = null; }
    };

    /** Time passes and nothing else happens: only the timer can lock. */
    private void idle(long ms) {
        now += ms;
        if (timer != null && now >= timerDue) {
            Runnable due = timer;
            timer = null;
            due.run();
        }
    }

    private final PocketLockState.Screen screen = new PocketLockState.Screen() {
        @Override public boolean isActive() { return screenActive; }
        @Override public void onVolumeUpEvent(boolean isDown) { }
        @Override public void onVolumeDownPress() { }
        @Override public void onVolumeDownRelease() { }
        @Override public void onDpadDownPress(long pressUptimeMs) { }
        @Override public void onDpadDownRelease(long pressUptimeMs, long releaseUptimeMs) { }
        @Override public void onOtherKeyPress(int keyCode) { }
    };

    @Before
    public void setUp() {
        lock = new IdlePocketLock(scheduler, new IdlePocketLock.Host() {
            @Override public boolean isRadio() { return true; }
            @Override public boolean isInChannel() { return true; }
            @Override public boolean isPocketLocked() { return PocketLockState.isLocked(); }
            @Override public int idleLockMinutes() { return 3; }
            @Override public void lock() {
                locks++;
                screenActive = true;
                PocketLockState.attach(screen);
            }
        }, () -> now);
        PocketLockState.setActions(new PocketLockState.Actions() {
            @Override public void announceTime() { }
            @Override public void replayLastTalk() { }
            @Override public void adjustVolume(int delta) { }
            @Override public void playUnlockAck() { }
            @Override public void playUnlockProgress() { }
            @Override public void playUnlockBroken() { }
            @Override public void onLocked() { }
            @Override public void onUnlocking() { }
            @Override public boolean isScreenKeptDark() { return false; }
            @Override public void onUnlocked() { lock.onUserActivity(); }
        });
        lock.onUserActivity();
    }

    @After
    public void tearDown() {
        PocketLockState.setActions(null);
        PocketLockState.detach(screen);
    }

    private void unlock() {
        screenActive = false;
        PocketLockState.detach(screen);
    }

    @Test
    public void theTimerLocksThreeMinutesAfterTheLastKeyPress() {
        idle(2 * MIN);
        lock.onUserActivity();
        idle(3 * MIN - 1);
        assertEquals(0, locks);
        idle(1);
        assertEquals(1, locks);
        idle(30 * MIN);
        assertEquals(1, locks);
    }

    /** After a long sleep the screen-on broadcast can come seconds late, behind the unlock. */
    @Test
    public void lateScreenOnAfterUnlockingDoesNotLockAgain() {
        now += 3 * MIN;
        lock.onScreenOn();
        assertEquals(1, locks);
        now += 57 * MIN;
        unlock();
        now += 1_100;
        lock.onScreenOn();
        assertEquals(1, locks);
        now += 2 * MIN;
        lock.onScreenOn();
        assertEquals(1, locks);
    }

    @Test
    public void threeIdleMinutesAfterUnlockingLockAgain() {
        now += 3 * MIN;
        lock.onScreenOn();
        unlock();
        now += 3 * MIN - 1;
        lock.onScreenOn();
        assertEquals(1, locks);
        now += 1;
        lock.onScreenOn();
        assertEquals(2, locks);
    }

    @Test
    public void comingBackToTheAppRestartsTheCount() {
        now += 2 * MIN;
        lock.onAppShown();
        now += 2 * MIN;
        lock.onScreenOn();
        assertEquals(0, locks);
    }

    /** Waking the radio also shows the app, maybe before the screen-on broadcast arrives. */
    @Test
    public void wakingPastTheIdleTimeStillLocks() {
        now += 10 * MIN;
        lock.onAppShown();
        lock.onScreenOn();
        assertEquals(1, locks);
    }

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
