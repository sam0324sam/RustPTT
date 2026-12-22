package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link FloorDedupe}: the TCP and UDP copies of one floor message act once. */
public class FloorDedupeTest {

    @Test
    public void secondCopyOfAnAnswerIsIgnored() {
        FloorDedupe d = new FloorDedupe();
        assertTrue(d.firstAnswer(5));
        assertFalse(d.firstAnswer(5));
        assertFalse(d.firstAnswer(5));
        assertTrue(d.firstAnswer(6));
        // An older request answered for the first time still counts as first (a stale GRANTED
        // nobody wants must be released, see PttController).
        assertTrue(d.firstAnswer(4));
        assertFalse(d.firstAnswer(4));
    }

    @Test
    public void answersAreRememberedForTheLastSixteenRequests() {
        FloorDedupe d = new FloorDedupe();
        for (int id = 1; id <= FloorDedupe.ANSWERED_KEEP; id++) {
            assertTrue(d.firstAnswer(id));
        }
        for (int id = 1; id <= FloorDedupe.ANSWERED_KEEP; id++) {
            assertFalse("copy of " + id, d.firstAnswer(id));
        }
        assertTrue(d.firstAnswer(FloorDedupe.ANSWERED_KEEP + 1));
        assertFalse(d.firstAnswer(FloorDedupe.ANSWERED_KEEP + 1));
    }

    @Test
    public void staleOrRepeatedStateIsIgnored() {
        FloorDedupe d = new FloorDedupe();
        assertTrue(d.newerState(3, true, 1)); // TAKEN 1
        assertFalse(d.newerState(3, true, 1)); // its UDP copy
        assertTrue(d.newerState(3, true, 2)); // IDLE 2
        assertFalse(d.newerState(3, true, 1)); // a TAKEN 1 copy arriving late: must not undo IDLE
        // Channels are independent.
        assertTrue(d.newerState(4, true, 1));
        // Without a seq nothing can be compared: it passes.
        assertTrue(d.newerState(3, false, 0));
    }

    @Test
    public void lateIdleOfThePreviousHoldDoesNotEndANewGrant() {
        FloorDedupe d = new FloorDedupe();
        assertTrue(d.newerState(3, true, 1)); // TAKEN by someone else
        // Their IDLE 2 travels slowly; our REQUEST is GRANTED with seq 3.
        d.noteGranted(3, true, 3);
        assertFalse("IDLE 2 is older than our grant", d.newerState(3, true, 2));
        assertTrue("REVOKED 4 of our hold applies", d.newerState(3, true, 4));
        // A GRANTED never lowers the channel's seq.
        d.noteGranted(3, true, 1);
        assertFalse(d.newerState(3, true, 4));
    }

    @Test
    public void reconnectStartsTheSeqOverButKeepsAnsweredIds() {
        FloorDedupe d = new FloorDedupe();
        d.newerState(3, true, 50);
        assertTrue(d.firstAnswer(9));
        d.onConnectionReset();
        assertTrue("a restarted server counts from 1 again", d.newerState(3, true, 1));
        assertFalse(d.firstAnswer(9));
    }

    @Test
    public void seqIsComparedUnsigned() {
        FloorDedupe d = new FloorDedupe();
        assertTrue(d.newerState(1, true, 0x7FFF_FFFF));
        assertTrue(d.newerState(1, true, 0x8000_0000));
        assertFalse(d.newerState(1, true, 0x7FFF_FFFF));
    }
}
