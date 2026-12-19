package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class CaptureBurstStatsTest {
    private static final long MS = 1_000_000L;

    @Test
    public void reportsTheWorstFrameOfABurst() {
        CaptureBurstStats stats = new CaptureBurstStats();
        stats.onFrameRead(0, 20 * MS, 320, 320);
        stats.onFrameProcessed(20 * MS, 23 * MS);
        stats.onFrameRead(20 * MS, 40 * MS, 200, 320);
        stats.onFrameProcessed(40 * MS, 41 * MS);

        assertEquals("frames=2 shortReads=1 maxReadInterval=20ms maxReadBlock=20ms maxProcess=3ms",
                stats.endBurst());
    }

    @Test
    public void thePttWaitInsideTheLastFrameIsNotProcessingTime() {
        CaptureBurstStats stats = new CaptureBurstStats();
        stats.onFrameRead(0, 20 * MS, 320, 320);
        stats.onFrameProcessed(20 * MS, 22 * MS);
        // Release: the record thread ends the burst from inside the frame callback, then
        // blocks until the next press, 110 s later.
        stats.onFrameRead(20 * MS, 40 * MS, 320, 320);
        stats.endBurst();
        stats.onFrameProcessed(40 * MS, 110_040 * MS);

        stats.onFrameRead(110_040 * MS, 110_060 * MS, 320, 320);
        stats.onFrameProcessed(110_060 * MS, 110_064 * MS);

        assertEquals("frames=1 shortReads=0 maxReadInterval=0ms maxReadBlock=20ms maxProcess=4ms",
                stats.endBurst());
    }

    @Test
    public void onlyTheInterruptedFrameIsDropped() {
        CaptureBurstStats stats = new CaptureBurstStats();
        stats.endBurst();
        stats.onFrameProcessed(0, 90_000 * MS);
        stats.onFrameRead(0, 20 * MS, 320, 320);
        stats.onFrameProcessed(20 * MS, 27 * MS);

        assertEquals("frames=1 shortReads=0 maxReadInterval=0ms maxReadBlock=20ms maxProcess=7ms",
                stats.endBurst());
    }
}
