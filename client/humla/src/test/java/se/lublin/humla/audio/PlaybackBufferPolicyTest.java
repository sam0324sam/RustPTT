package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PlaybackBufferPolicyTest {
    private static final int RATE = 48_000;
    /** What the G393 creates: 7688 bytes, about 80 ms. */
    private static final int CAPACITY = 3844;
    private static final int CHUNK = 960;

    private final PlaybackBufferPolicy mPolicy = new PlaybackBufferPolicy(RATE);

    /** Writes chunks without starving until the buffer has been full once. */
    private void fill(int bufferFrames) {
        for (int written = 0; written <= bufferFrames; written += CHUNK) {
            assertFalse(mPolicy.onChunkWritten(CHUNK, 0, bufferFrames));
        }
    }

    @Test
    public void keepsTheFullBufferUnlessAskedForAKnownSmallerOne() {
        for (String setting : new String[] {null, "", "80", "0", "-40", "20", "100", "abc"}) {
            mPolicy.onSetting(setting);
            assertEquals("setting " + setting, CAPACITY, mPolicy.targetFrames(CAPACITY));
        }
    }

    @Test
    public void shrinksTo60Or40Ms() {
        mPolicy.onSetting("60");
        assertEquals(2880, mPolicy.targetFrames(CAPACITY));
        mPolicy.onSetting(" 40 ");
        assertEquals(1920, mPolicy.targetFrames(CAPACITY));
    }

    @Test
    public void neverAsksForMoreThanTheTrackHolds() {
        mPolicy.onSetting("60");
        assertEquals(1920, mPolicy.targetFrames(1920));
    }

    @Test
    public void starvingMidStreamGoesBackToTheFullBufferForGood() {
        mPolicy.onSetting("40");
        fill(1920);
        assertTrue(mPolicy.onChunkWritten(CHUNK, 1, 1920));
        assertEquals(CAPACITY, mPolicy.targetFrames(CAPACITY));
        assertEquals(1, mPolicy.starvedCount());
        // The next bursts read the same setting again: still the full buffer.
        mPolicy.onFlowStart();
        mPolicy.onSetting("40");
        assertEquals(CAPACITY, mPolicy.targetFrames(CAPACITY));
    }

    @Test
    public void anUnderrunBeforeTheBufferFirstFillsIsNotStarvation() {
        // A track primed for the permit tone plays empty, which the system counts as an underrun.
        mPolicy.onSetting("40");
        mPolicy.onFlowStart();
        assertFalse(mPolicy.onChunkWritten(CHUNK, 1, 1920));
        assertFalse(mPolicy.onChunkWritten(CHUNK, 1, 1920));
        assertEquals(1920, mPolicy.targetFrames(CAPACITY));
        assertEquals(0, mPolicy.starvedCount());
    }

    @Test
    public void everyNewFlowMustFillTheBufferAgain() {
        mPolicy.onSetting("40");
        fill(1920);
        mPolicy.onFlowStart();
        assertFalse(mPolicy.onChunkWritten(CHUNK, 1, 1920));
        assertEquals(1920, mPolicy.targetFrames(CAPACITY));
    }

    @Test
    public void starvingWithTheFullBufferIsOnlyCounted() {
        mPolicy.onSetting("80");
        fill(CAPACITY);
        assertFalse(mPolicy.onChunkWritten(CHUNK, 2, CAPACITY));
        assertEquals(2, mPolicy.starvedCount());
        // It says nothing about a smaller buffer the tester asks for later.
        mPolicy.onSetting("60");
        assertEquals(2880, mPolicy.targetFrames(CAPACITY));
    }

    @Test
    public void asksOnceEvenIfTheSystemGivesAnotherSize() {
        mPolicy.onSetting("40");
        assertEquals(1920, mPolicy.sizeToRequest(CAPACITY, CAPACITY));
        mPolicy.onSizeSet(2048);
        assertEquals(-1, mPolicy.sizeToRequest(CAPACITY, 2048));
        // A re-created track is back at its full size: ask again.
        assertEquals(1920, mPolicy.sizeToRequest(CAPACITY, CAPACITY));
    }

    @Test
    public void neverTouchesTheTrackAtTheDefaultSetting() {
        assertEquals(-1, mPolicy.sizeToRequest(CAPACITY, CAPACITY));
    }

    @Test
    public void aDifferentSettingIsANewTry() {
        mPolicy.onSetting("40");
        fill(1920);
        assertTrue(mPolicy.onChunkWritten(CHUNK, 1, 1920));
        mPolicy.onSetting("60");
        assertEquals(2880, mPolicy.targetFrames(CAPACITY));
    }
}
