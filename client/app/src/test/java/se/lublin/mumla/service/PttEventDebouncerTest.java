package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PttEventDebouncerTest {

    private static final class FakeClock implements PttEventDebouncer.Clock {
        long nowMs = 1_000L;

        @Override
        public long elapsedRealtime() {
            return nowMs;
        }
    }

    @Test
    public void suppressesDuplicateFromLogcatAfterBroadcastWithinWindow() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        assertTrue(debouncer.isPressed());

        clock.nowMs += 15L;
        assertFalse(debouncer.shouldAcceptDown(PttEventDebouncer.Source.LOGCAT));
        assertEquals(1L, debouncer.getDedupedCount());

        clock.nowMs += 1_000L;
        assertTrue(debouncer.shouldAcceptUp(PttEventDebouncer.Source.BROADCAST));
        assertFalse(debouncer.isPressed());

        clock.nowMs += 20L;
        assertFalse(debouncer.shouldAcceptUp(PttEventDebouncer.Source.LOGCAT));
        assertEquals(2L, debouncer.getDedupedCount());
    }

    @Test
    public void suppressesDuplicateFromBroadcastAfterLogcatWithinWindow() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.LOGCAT));
        clock.nowMs += 30L;
        assertFalse(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        assertEquals(1L, debouncer.getDedupedCount());

        clock.nowMs += 500L;
        assertTrue(debouncer.shouldAcceptUp(PttEventDebouncer.Source.LOGCAT));
        clock.nowMs += 25L;
        assertFalse(debouncer.shouldAcceptUp(PttEventDebouncer.Source.BROADCAST));
        assertEquals(2L, debouncer.getDedupedCount());
    }

    @Test
    public void fastTapWithDelayedCrossSourceDownDoesNotCauseGhostPress() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        clock.nowMs += 20L;
        assertTrue(debouncer.shouldAcceptUp(PttEventDebouncer.Source.BROADCAST));
        assertFalse(debouncer.isPressed());

        // Delayed Logcat DOWN from the same tap arrives 10ms after Broadcast UP (30ms after DOWN)
        clock.nowMs += 10L;
        assertFalse(debouncer.shouldAcceptDown(PttEventDebouncer.Source.LOGCAT));
        assertFalse(debouncer.isPressed());

        // Delayed Logcat UP arrives 15ms later (25ms after Broadcast UP)
        clock.nowMs += 15L;
        assertFalse(debouncer.shouldAcceptUp(PttEventDebouncer.Source.LOGCAT));
        assertEquals(2L, debouncer.getDedupedCount());
    }

    @Test
    public void allowsFastLegitimateDoubleTapFromSameSource() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        clock.nowMs += 40L;
        assertTrue(debouncer.shouldAcceptUp(PttEventDebouncer.Source.BROADCAST));

        // Second deliberate press from the same source 30ms after UP
        clock.nowMs += 30L;
        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        assertTrue(debouncer.isPressed());
        assertEquals(0L, debouncer.getDedupedCount());
    }

    @Test
    public void suppressesSameSourceBounceWhileAlreadyPressed() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        clock.nowMs += 10L;
        assertFalse(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        assertEquals(1L, debouncer.getDedupedCount());
    }

    @Test
    public void recoversCleanlyAfterMissedUpEvent() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        // Simulate missed UP; 3 seconds later user presses again
        clock.nowMs += 3_000L;
        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
    }

    @Test
    public void clearPressedStateResetsPressedWithoutBreakingDedup() {
        FakeClock clock = new FakeClock();
        PttEventDebouncer debouncer = new PttEventDebouncer(clock, 80L);

        assertTrue(debouncer.shouldAcceptDown(PttEventDebouncer.Source.BROADCAST));
        debouncer.clearPressedState();
        assertFalse(debouncer.isPressed());

        // Cross-source mirror arriving 10ms later is still suppressed
        clock.nowMs += 10L;
        assertFalse(debouncer.shouldAcceptDown(PttEventDebouncer.Source.LOGCAT));
    }

    @Test
    public void parsesInterceptKeyCodeFromWindowManagerLog() {
        assertEquals(24, HardwareKeyBridge.parseInterceptKeyCode(
                "interceptKeyTq keycode=24 interactive=false keyguardActive=false"));
        assertEquals(20, HardwareKeyBridge.parseInterceptKeyCode(
                "interceptKeyTq keycode=20 interactive=false"));
        assertEquals(-1, HardwareKeyBridge.parseInterceptKeyCode("no keycode here"));
        assertEquals(-1, HardwareKeyBridge.parseInterceptKeyCode("keycode=abc"));
        assertEquals(-1, HardwareKeyBridge.parseInterceptKeyCode(null));
    }
}
