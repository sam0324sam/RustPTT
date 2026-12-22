package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PermitToneEndTrackerTest {
    private static final long MS = 1_000_000L;
    private static final int RATE = 48_000;

    @Test
    public void projectsTheTimestampToTheToneEnd() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        // Frame 2_400 was presented at t=1050 ms, so frame 4_800 is 50 ms later.
        long at = tracker.resolve(true, 2_400L, 1_050 * MS, 3_000L, 1_060 * MS, RATE, -1L, false);
        assertEquals(1_100 * MS, at);
        assertFalse(tracker.isPending());
    }

    @Test
    public void shortPermitToneEndingInsideAChunkIsTimedToTheSample() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        // 50 ms tone, written right after play(): ends 480 frames into the third 960-frame chunk.
        tracker.onToneEndWritten(2 * 960L + 480L);
        // Frame 0 was presented at t=2000 ms.
        long at = tracker.resolve(true, 1L, 2_000 * MS, 0L, 1_990 * MS, RATE, -1L, false);
        assertEquals(2_050 * MS, at, MS / 10);
    }

    @Test
    public void waitsWhileNeitherTimestampNorHeadKnowsTheEnd() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        assertEquals(-1L, tracker.resolve(false, 0L, 0L, 960L, 1_000 * MS, RATE, -1L, false));
        assertTrue(tracker.isPending());
    }

    @Test
    public void fallsBackToTheHeadOnceTheToneIsConsumed() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        long at = tracker.resolve(false, 0L, 0L, 4_800L, 1_000 * MS, RATE, -1L, false);
        assertEquals(1_000 * MS + PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS, at);
    }

    @Test
    public void settlesWithTheRemainingFramesWhenTheTrackStops() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        long at = tracker.resolve(false, 0L, 0L, 3_840L, 1_000 * MS, RATE, -1L, true);
        assertEquals(1_020 * MS + PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS, at);
    }

    @Test
    public void ignoresAStaleTimestamp() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        // A timestamp from long ago would put the tone end 400 ms in the past.
        assertEquals(-1L, tracker.resolve(true, 4_800L, 600 * MS, 960L, 1_000 * MS, RATE, -1L, false));
        assertTrue(tracker.isPending());
    }

    @Test
    public void nothingPendingResolvesToNothing() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        assertEquals(-1L, tracker.resolve(true, 1L, 1L, 1L, 1L, RATE, -1L, true));
        tracker.onToneEndWritten(10L);
        tracker.cancel();
        assertEquals(-1L, tracker.resolve(true, 1L, 1L, 100L, 1L, RATE, -1L, true));
    }

    @Test
    public void timestampLevelIsReported() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        tracker.resolve(true, 2_400L, 1_050 * MS, 3_000L, 1_060 * MS, RATE, 30 * MS, false);
        assertEquals(PermitToneEndTracker.Level.TIMESTAMP, tracker.lastLevel());
    }

    @Test
    public void withoutATimestampTheSystemLatencyIsUsed() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        long at = tracker.resolve(false, 0L, 0L, 4_800L, 1_000 * MS, RATE, 35 * MS, false);
        assertEquals(1_035 * MS, at);
        assertEquals(PermitToneEndTracker.Level.SYSTEM_LATENCY, tracker.lastLevel());
    }

    @Test
    public void anImplausibleSystemLatencyFallsBackToTheDefault() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        long at = tracker.resolve(false, 0L, 0L, 4_800L, 1_000 * MS, RATE,
                PermitToneEndTracker.MAX_SYSTEM_LATENCY_NANOS + MS, false);
        assertEquals(1_000 * MS + PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS, at);
        assertEquals(PermitToneEndTracker.Level.DEFAULT, tracker.lastLevel());
    }

    @Test
    public void theDefaultLatencyIsBiasedEarly() {
        // Opening the gate early costs at most a few ms of beep tail; late would cut speech.
        assertTrue(PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS <= 20 * MS);
    }

    @Test
    public void aStaleTimestampFallsThroughToTheNextLevel() {
        PermitToneEndTracker tracker = new PermitToneEndTracker();
        tracker.onToneEndWritten(4_800L);
        long at = tracker.resolve(true, 4_800L, 600 * MS, 4_800L, 1_000 * MS, RATE, 40 * MS, false);
        assertEquals(1_040 * MS, at);
        assertEquals(PermitToneEndTracker.Level.SYSTEM_LATENCY, tracker.lastLevel());
    }
}
