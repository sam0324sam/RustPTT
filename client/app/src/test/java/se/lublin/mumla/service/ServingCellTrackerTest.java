package se.lublin.mumla.service;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ServingCellTrackerTest {

    @Test
    public void firstCellOnlySeeds() {
        ServingCellTracker t = new ServingCellTracker();
        assertFalse(t.onServingCell("L:1:100"));
    }

    @Test
    public void sameCellIsNotMovement() {
        ServingCellTracker t = new ServingCellTracker();
        t.onServingCell("L:1:100");
        assertFalse(t.onServingCell("L:1:100"));
    }

    @Test
    public void newCellIsMovement() {
        ServingCellTracker t = new ServingCellTracker();
        t.onServingCell("L:1:100");
        assertTrue(t.onServingCell("L:1:200"));
    }

    @Test
    public void flappingBetweenTwoCellsTriggersOnlyOnce() {
        ServingCellTracker t = new ServingCellTracker();
        t.onServingCell("A");
        assertTrue(t.onServingCell("B"));
        assertFalse(t.onServingCell("A"));
        assertFalse(t.onServingCell("B"));
        assertFalse(t.onServingCell("A"));
    }

    @Test
    public void thirdCellAfterFlappingIsMovement() {
        ServingCellTracker t = new ServingCellTracker();
        t.onServingCell("A");
        t.onServingCell("B");
        t.onServingCell("A");
        assertTrue(t.onServingCell("C"));
        // C replaced B in the history: going back to B counts as moving on.
        assertTrue(t.onServingCell("B"));
    }

    @Test
    public void unknownCellIsIgnored() {
        ServingCellTracker t = new ServingCellTracker();
        t.onServingCell("A");
        assertFalse(t.onServingCell(null));
        assertFalse(t.onServingCell(""));
        assertFalse(t.onServingCell("A"));
    }
}
