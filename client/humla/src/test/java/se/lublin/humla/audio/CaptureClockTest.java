package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CaptureClockTest {
    private static final long MS = 1_000_000L;
    private static final int RATE = 48_000;
    private static final int FRAME = 480;

    @Test
    public void usesTheTimestampToSeeBufferedBacklog() {
        CaptureClock clock = new CaptureClock();
        // Frame position 10_080 was captured at t=1000 ms; we just read up to 9_600, i.e.
        // our frame ended 480 frames (10 ms) before that.
        long start = clock.frameStartNanos(true, 10_080L, 1_000 * MS, 9_600L, FRAME, RATE,
                1_005 * MS);
        assertEquals(980 * MS, start);
        assertTrue(clock.takeSummary().contains("ts:1/fallback:0"));
    }

    @Test
    public void withoutATimestampTheFrameEndsAtTheRead() {
        CaptureClock clock = new CaptureClock();
        assertEquals(490 * MS, clock.frameStartNanos(false, 0L, 0L, 480L, FRAME, RATE, 500 * MS));
        assertTrue(clock.takeSummary().contains("ts:0/fallback:1"));
    }

    @Test
    public void rejectsATimestampThatPutsTheFrameInTheFuture() {
        CaptureClock clock = new CaptureClock();
        // Position domain mismatch: claims our frame ends 1 s after the read returned.
        long start = clock.frameStartNanos(true, 0L, 1_000 * MS, 48_000L, FRAME, RATE, 1_000 * MS);
        assertEquals(990 * MS, start);
    }

    @Test
    public void rejectsATimestampWithAnImpossibleBacklog() {
        CaptureClock clock = new CaptureClock();
        long start = clock.frameStartNanos(true, 96_000L, 1_000 * MS, 480L, FRAME, RATE, 1_000 * MS);
        assertEquals(990 * MS, start);
        assertTrue(clock.takeSummary().contains("ts:0/fallback:1"));
    }
}
