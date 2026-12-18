package se.lublin.mumla.location;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class LeadTimeEstimatorTest {
    @Test public void startsAt45ForRadioOnCellular() {
        assertEquals(45, new LeadTimeEstimator(true).leadSeconds());
    }
    @Test public void startsAt15Otherwise() {
        assertEquals(15, new LeadTimeEstimator(false).leadSeconds());
    }
    @Test public void adaptsToLastFixPlusMargin() {
        LeadTimeEstimator e = new LeadTimeEstimator(false);
        e.onFixTook(30);
        assertEquals(35, e.leadSeconds());
    }
    @Test public void clampsTo20And75() {
        LeadTimeEstimator e = new LeadTimeEstimator(false);
        e.onFixTook(2);
        assertEquals(20, e.leadSeconds());
        e.onFixTook(90);
        assertEquals(75, e.leadSeconds());
    }
    @Test public void timeoutGoesTo75() {
        LeadTimeEstimator e = new LeadTimeEstimator(true);
        e.onTimeout();
        assertEquals(75, e.leadSeconds());
    }
}
