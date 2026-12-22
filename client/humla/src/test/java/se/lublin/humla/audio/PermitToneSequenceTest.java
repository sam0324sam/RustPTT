package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

public class PermitToneSequenceTest {
    @Test
    public void endsMatchTheTonesInQueueOrder() {
        PermitToneSequence seq = new PermitToneSequence();
        long first = seq.onQueued();
        long second = seq.onQueued();
        assertEquals(first, seq.onEnded());
        assertEquals(second, seq.onEnded());
        assertEquals(-1L, seq.onEnded());
    }

    @Test
    public void aStaleEndDoesNotMatchTheNewPress() {
        // Press, quick release, press again: the first beep's end arrives after the second
        // press queued its own tone. It carries the first ordinal, not the second.
        PermitToneSequence seq = new PermitToneSequence();
        long oldTone = seq.onQueued();
        long newTone = seq.onQueued();
        long reported = seq.onEnded();
        assertEquals(oldTone, reported);
        assertNotEquals(newTone, reported);
        assertEquals(newTone, seq.onEnded());
    }

    @Test
    public void tonesDroppedByAStopAreSkipped() {
        PermitToneSequence seq = new PermitToneSequence();
        seq.onQueued();
        seq.onQueued();
        seq.onAllDropped();
        assertEquals(-1L, seq.onEnded());
        long next = seq.onQueued();
        assertEquals(next, seq.onEnded());
    }

    @Test
    public void lastQueuedIsTheNewestOrdinal() {
        PermitToneSequence seq = new PermitToneSequence();
        assertEquals(0L, seq.lastQueued());
        seq.onQueued();
        assertEquals(2L, seq.onQueued());
        assertEquals(2L, seq.lastQueued());
    }
}
