package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PreGateRingTest {
    private static final long MS = 1_000_000L;
    private static final int RATE = 48_000;
    private static final int FRAME = 480; // 10 ms

    /** Pushes frames of 10 ms starting at {@code firstMs}, each filled with its index + 1. */
    private static PreGateRing ringWith(int capacity, int frames, long firstMs) {
        PreGateRing ring = new PreGateRing(capacity, FRAME);
        short[] buf = new short[FRAME];
        for (int i = 0; i < frames; i++) {
            java.util.Arrays.fill(buf, (short) (i + 1));
            ring.push(buf, FRAME, (firstMs + 10L * i) * MS);
        }
        return ring;
    }

    @Test
    public void sizesTheRingForTheWantedDuration() {
        assertEquals(60, PreGateRing.framesFor(600, FRAME, RATE));
        assertTrue(PreGateRing.framesFor(500, FRAME, RATE) * 10 >= 500);
    }

    @Test
    public void gateInsideAFrameSilencesOnlyTheSamplesBeforeIt() {
        PreGateRing ring = ringWith(60, 20, 1_000);
        // Frame 5 spans 1050..1060 ms; the gate at 1053.5 ms is 168 samples into it.
        PreGateRing.Selection sel = ring.select(1_053_500_000L, RATE);
        assertEquals(5, sel.index);
        assertEquals(168, sel.silenceSamples);
        assertFalse(sel.gateBeforeRing);
    }

    @Test
    public void lateDecisionStillStartsAtTheGateNotAtTheNewestFrame() {
        // The gate decision reaches the record thread 150 ms after the gate: the frames
        // captured meanwhile are encoded, none dropped.
        PreGateRing ring = ringWith(60, 30, 1_000);
        PreGateRing.Selection sel = ring.select(1_120 * MS, RATE);
        assertEquals(12, sel.index);
        assertEquals(0, sel.silenceSamples);
        assertEquals(18, ring.size() - sel.index);
    }

    @Test
    public void gateOnAFrameBoundaryTakesTheWholeFrame() {
        PreGateRing ring = ringWith(60, 10, 1_000);
        PreGateRing.Selection sel = ring.select(1_030 * MS, RATE);
        assertEquals(3, sel.index);
        assertEquals(0, sel.silenceSamples);
    }

    @Test
    public void earlyGateStartsAtTheOldestFrame() {
        // Biased early: a gate before the mic's first frame takes everything kept.
        PreGateRing ring = ringWith(60, 10, 1_000);
        PreGateRing.Selection sel = ring.select(990 * MS, RATE);
        assertEquals(0, sel.index);
        assertTrue(sel.gateBeforeRing);
    }

    @Test
    public void futureGateWaitsForMoreFrames() {
        PreGateRing ring = ringWith(60, 10, 1_000);
        assertNull(ring.select(1_100 * MS, RATE)); // newest frame ends at 1100 ms
        assertNull(new PreGateRing(4, FRAME).select(0L, RATE));
    }

    @Test
    public void overwritesTheOldestWhenFullAndCountsIt() {
        PreGateRing ring = ringWith(10, 15, 1_000);
        assertEquals(10, ring.size());
        assertEquals(5, ring.droppedFrames());
        assertEquals(1_050 * MS, ring.startNanos(0));
        short[] out = new short[FRAME];
        assertEquals(FRAME, ring.copy(0, out));
        assertEquals(6, out[0]);
        // A gate older than what is kept is flagged (audio was lost).
        assertTrue(ring.select(1_020 * MS, RATE).gateBeforeRing);
    }

    @Test
    public void framesComeOutInCaptureOrder() {
        PreGateRing ring = ringWith(8, 12, 0);
        short[] out = new short[FRAME];
        for (int i = 0; i < ring.size(); i++) {
            ring.copy(i, out);
            assertEquals(5 + i, out[0]);
        }
    }

    @Test
    public void clearEmptiesTheRing() {
        PreGateRing ring = ringWith(8, 12, 0);
        ring.clear();
        assertEquals(0, ring.size());
        assertEquals(0, ring.droppedFrames());
        assertNull(ring.select(0L, RATE));
    }

    @Test
    public void burstReadGapsAreClosedOnTheEarlySide() {
        // Reads come two 10 ms frames per 20 ms HAL period; with read-end estimates the frames
        // look like 0..10, 0.1..10.1, then 20..30, 20.1..30.1: a gap from 10.1 to 20 ms.
        PreGateRing ring = new PreGateRing(10, FRAME);
        short[] buf = new short[FRAME];
        long[] starts = {0L, 100_000L, 20 * MS, 20 * MS + 100_000L};
        for (int i = 0; i < starts.length; i++) {
            java.util.Arrays.fill(buf, (short) (i + 1));
            ring.push(buf, FRAME, 1_000 * MS + starts[i]);
        }
        // Rebuilt as one contiguous timeline: frames start at -9.9, 0.1, 10.1, 20.1.
        // A gate at 15 ms falls 4.9 ms into frame 2 instead of in the gap before frame 3.
        PreGateRing.Selection sel = ring.select(1_015 * MS, RATE);
        assertEquals(2, sel.index);
        assertEquals(235, sel.silenceSamples);
        assertEquals(1_015 * MS, sel.captureNanos);
    }

    @Test
    public void captureTimeOfAWholeFrameIsItsStart() {
        PreGateRing ring = ringWith(60, 10, 1_000);
        assertEquals(1_030 * MS, ring.select(1_030 * MS, RATE).captureNanos);
    }

    @Test
    public void aLateReadOfTheNewestFrameDoesNotOpenAGap() {
        // Frames 0..2 read on time (1000, 1010, 1020 ms); frame 3 read 8 ms late (1038).
        PreGateRing ring = new PreGateRing(10, FRAME);
        short[] buf = new short[FRAME];
        long[] starts = {1_000 * MS, 1_010 * MS, 1_020 * MS, 1_038 * MS};
        for (long st : starts) {
            ring.push(buf, FRAME, st);
        }
        // Its samples follow frame 2 directly: true start 1030 ms. A gate at 1032 ms is 2 ms in.
        PreGateRing.Selection sel = ring.select(1_032 * MS, RATE);
        assertEquals(3, sel.index);
        assertEquals(96, sel.silenceSamples);
        assertEquals(1_032 * MS, sel.captureNanos);
    }

    @Test
    public void afterAMuteTheOldGateStartsAtTheFirstUnmutedFrame() {
        // Armed press: frames kept from 1000 ms, gate at 1050 ms, then a mute at 1100 ms. The
        // record thread empties the ring while muted and keeps nothing; after the unmute at
        // 1300 ms the old gate predates every kept frame, so only post-unmute audio is sent.
        PreGateRing ring = ringWith(60, 10, 1_000);
        ring.clear(); // the mute
        short[] buf = new short[FRAME];
        java.util.Arrays.fill(buf, (short) 77);
        ring.push(buf, FRAME, 1_300 * MS);
        PreGateRing.Selection sel = ring.select(1_050 * MS, RATE);
        assertEquals(0, sel.index);
        assertTrue(sel.gateBeforeRing);
        assertEquals(1_300 * MS, sel.captureNanos);
        short[] out = new short[FRAME];
        ring.copy(sel.index, out);
        assertEquals(77, out[0]);
    }
}
