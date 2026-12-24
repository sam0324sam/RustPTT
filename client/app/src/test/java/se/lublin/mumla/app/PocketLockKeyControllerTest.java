package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The 5 quick DPAD_DOWN presses that unlock. Every press has the time it was made and the later
 * time the app got round to it: only the first may count.
 */
public class PocketLockKeyControllerTest {
    /** Press times of a real unlock on a G393: gaps of 155, 169, 171 and 169 ms. */
    private static final long[] DEVICE_PRESSES = {0, 155, 324, 495, 664};
    private static final long START = 100_000L;

    private long mNow = START;
    private int mUnlocks;
    private int mTicks;
    private int mBroken;
    private int mReplays;
    private int mVolume;
    private final PocketLockKeyController mController = new PocketLockKeyController(
            new PocketLockKeyController.Callback() {
                @Override public void onAnnounceTime() { }
                @Override public void onVolumeStep(int delta) { mVolume += delta; }
                @Override public void onReplay() { mReplays++; }
                @Override public void onUnlock() { mUnlocks++; }
                @Override public void onUnlockProgress() { mTicks++; }
                @Override public void onUnlockBroken() { mBroken++; }
            }, () -> mNow);

    /** A press made at {@code at} and handled {@code late} ms after that. */
    private void press(long at, long late) {
        mNow = Math.max(mNow, START + at + late);
        mController.onDpadDownPress(0, START + at);
    }

    private void press(long at) {
        press(at, 0);
    }

    @Test
    public void theRecordedPressesUnlock() {
        for (long at : DEVICE_PRESSES) press(at);
        assertEquals(1, mUnlocks);
    }

    @Test
    public void aFirstPressHandledLateStillCounts() {
        for (long late = 40; late <= 100; late += 10) {
            mUnlocks = 0;
            mController.onOtherKeyPress(4);
            long base = late * 1_000;
            press(base, late);
            for (int i = 1; i < DEVICE_PRESSES.length; i++) press(base + DEVICE_PRESSES[i]);
            assertEquals("first press handled " + late + " ms late", 1, mUnlocks);
        }
    }

    @Test
    public void pressesHandledInOneGoAfterAStallCount() {
        for (long at : DEVICE_PRESSES) press(at, 700 - at);
        assertEquals(1, mUnlocks);
    }

    @Test
    public void aBounceIsNoPress() {
        for (int i = 0; i < 4; i++) {
            press(DEVICE_PRESSES[i]);
            press(DEVICE_PRESSES[i] + 30);
            press(DEVICE_PRESSES[i] + 119);
        }
        assertEquals("4 presses, each with two bounces", 0, mUnlocks);
        press(DEVICE_PRESSES[4]);
        assertEquals(1, mUnlocks);
    }

    private void release(long pressedAt, long at) {
        mNow = Math.max(mNow, START + at);
        mController.onDpadDownRelease(START + pressedAt, START + at);
    }

    /** The first press was logged late, but its release was seen: the next one is no bounce. */
    @Test
    public void aPressSoonAfterTheReleaseCounts() {
        press(0);
        release(0, 10);
        press(78);
        press(268);
        press(448);
        assertEquals(0, mUnlocks);
        press(638);
        assertEquals(1, mUnlocks);
    }

    @Test
    public void aBounceIsNoPressThoughItsReleaseWasSeen() {
        for (int i = 0; i < 4; i++) {
            long at = i * 200L;
            press(at);
            release(at, at + 3);
            press(at + 6); // on pressing
            release(at + 6, at + 85);
            press(at + 114); // on letting go
            release(at + 114, at + 118);
        }
        assertEquals(0, mUnlocks);
        press(800);
        assertEquals(1, mUnlocks);
    }

    /** The lock screen gets the logged press again, with its true and earlier time. */
    @Test
    public void theSamePressFromBothSourcesCountsOnceThoughItsReleaseWasSeen() {
        for (int i = 0; i < 4; i++) {
            long at = i * 200L;
            press(at);
            release(at, at + 40);
            press(at - 50, 100);
            press(at + 30, 30);
        }
        assertEquals(0, mUnlocks);
    }

    /** The log is behind: this is the release of the press before the last one. */
    @Test
    public void anOlderReleaseSaysNothingAboutTheLastPress() {
        for (int i = 0; i < 4; i++) {
            long at = i * 200L;
            press(at);
            release(at - 200, at + 5);
            press(at + 45); // the same press, from the log
        }
        assertEquals(0, mUnlocks);
    }

    /** A bounce handled late looks like a press of its own by the time it is handled. */
    @Test
    public void aBounceHandledLateIsNoPress() {
        for (int i = 0; i < 4; i++) {
            press(DEVICE_PRESSES[i]);
            press(DEVICE_PRESSES[i] + 20, 125);
        }
        assertEquals(0, mUnlocks);
    }

    /** One press seen by both sources: the log line is read after the time the key event carries. */
    @Test
    public void onePressFromBothSourcesCountsOnceInEitherOrder() {
        for (int i = 0; i < 4; i++) {
            long at = DEVICE_PRESSES[i];
            boolean logFirst = i % 2 == 0;
            press(logFirst ? at + 60 : at);
            press(logFirst ? at : at + 60);
        }
        assertEquals(0, mUnlocks);
        press(DEVICE_PRESSES[4]);
        assertEquals("the later time of the same press must not swallow the next one", 1, mUnlocks);
    }

    /** The log reader fell behind: the earlier press comes after the later one. */
    @Test
    public void anEarlierPressArrivingLateCounts() {
        press(155, 0);
        press(0, 200);
        press(324);
        press(495);
        assertEquals(0, mUnlocks);
        press(664);
        assertEquals(1, mUnlocks);
    }

    @Test
    public void slowPressesDoNotUnlock() {
        for (int i = 0; i < 10; i++) press(i * 801L);
        assertEquals(0, mUnlocks);
    }

    @Test
    public void anotherKeyStartsTheCountAgain() {
        for (int i = 0; i < 4; i++) press(DEVICE_PRESSES[i]);
        mController.onOtherKeyPress(4);
        press(DEVICE_PRESSES[4]);
        assertEquals(0, mUnlocks);
    }

    private void pressTimes(int count) {
        for (int i = 0; i < count; i++) press(DEVICE_PRESSES[i]);
    }

    @Test
    public void everyPressFromTheSecondTicksAndTheLastUnlocksInstead() {
        press(0);
        assertEquals("one press may be an accident", 0, mTicks);
        pressTimes(5);
        assertEquals(3, mTicks);
        assertEquals(1, mUnlocks);
        assertEquals(0, mBroken);
    }

    @Test
    public void aBounceDoesNotTick() {
        press(0);
        press(30);
        assertEquals(0, mTicks);
    }

    @Test
    public void givingUpIsHeardOnceFromTheSecondPressOn() {
        pressTimes(1);
        mController.onUnlockTimeout();
        assertEquals(0, mBroken);
        mNow += 5_000;
        press(5_000);
        press(5_200);
        mController.onUnlockTimeout();
        mController.onUnlockTimeout();
        assertEquals(1, mBroken);
        press(5_400);
        assertEquals("the count started again", 1, mTicks);
    }

    @Test
    public void aWrongKeyIsHeardButThePttIsNot() {
        pressTimes(3);
        mController.onOtherKeyPress(4);
        mController.onOtherKeyPress(4);
        assertEquals(1, mBroken);
        for (int ptt : new int[]{131, 132}) {
            press(10_000 + ptt * 1_000);
            press(10_200 + ptt * 1_000);
            mController.onOtherKeyPress(ptt);
        }
        assertEquals("the talk-permit tone follows", 1, mBroken);
    }

    /** Volume- goes down at {@code at}; {@link PocketLockKeyController#onVolumeDownHeld} is the timer. */
    private void volumeDown(long at) {
        mNow = START + at;
        mController.onVolumeDownPress(false);
    }

    @Test
    public void holdingVolumeDownReplaysOnce() {
        volumeDown(1_000);
        assertEquals("not before it is held", 0, mReplays);
        mController.onVolumeDownHeld();
        for (int i = 0; i < 5; i++) mController.onVolumeDownPress(true);
        mController.onVolumeDownHeld();
        mController.onVolumeDownRelease();
        assertEquals(1, mReplays);
        assertEquals(0, mVolume);
        // The hold is no first click.
        volumeDown(1_700);
        mController.onVolumeDownRelease();
        assertEquals(0, mVolume);
    }

    @Test
    public void aShortPressOfVolumeDownDoesNothing() {
        volumeDown(1_000);
        mController.onVolumeDownRelease();
        mController.onVolumeDownHeld();
        assertEquals(0, mReplays);
        assertEquals(0, mVolume);
    }

    @Test
    public void aDoubleClickTurnsDownAndNeverReplays() {
        volumeDown(1_000);
        mController.onVolumeDownRelease();
        volumeDown(1_300);
        assertEquals(-1, mVolume);
        mController.onVolumeDownHeld(); // the second click is held
        mController.onVolumeDownRelease();
        assertEquals(0, mReplays);
    }

    /** The key that locked is still down: its repeats, and its late release, are no new press. */
    @Test
    public void thePressThatLockedDoesNotReplay() {
        volumeDown(100);
        mController.onVolumeDownHeld();
        for (long at = 200; at < 3_000; at += 50) {
            mNow = START + at;
            mController.onVolumeDownPress(true);
            mController.onVolumeDownHeld();
        }
        mController.onVolumeDownRelease();
        mController.onVolumeDownHeld();
        assertEquals(0, mReplays);
        volumeDown(4_000);
        mController.onVolumeDownHeld();
        assertEquals("the next one does", 1, mReplays);
    }

    @Test
    public void anotherKeyEndsTheHold() {
        Runnable[] others = {
                () -> mController.onOtherKeyPress(131), // PTT
                () -> mController.onVolumeUpEvent(true, 0),
                () -> mController.onDpadDownPress(0, mNow),
        };
        long at = 1_000;
        for (Runnable other : others) {
            volumeDown(at);
            other.run();
            mController.onVolumeDownHeld();
            mController.onVolumeDownRelease();
            at += 2_000;
        }
        assertEquals(0, mReplays);
    }

    @Test
    public void aHeldKeyIsOnePress() {
        press(0);
        for (int i = 1; i < 10; i++) mController.onDpadDownPress(i, START + i * 200L);
        assertEquals(0, mUnlocks);
    }
}
