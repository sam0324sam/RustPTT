package se.lublin.mumla.location;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SamplingPolicyTest {
    private final SamplingPolicy p = new SamplingPolicy();

    @Test public void minIntervalIs60s() {
        assertFalse(p.shouldSample(159_999, 100_000, 0, false));
        assertTrue(p.shouldSample(160_000, 100_000, 0, false));
    }
    @Test public void reportNowBypassesEverything() {
        assertTrue(p.shouldSample(100_001, 100_000, 999_999, true));
    }
    @Test public void respectsNextAllowed() {
        assertFalse(p.shouldSample(500_000, 0, 600_000, false));
        assertTrue(p.shouldSample(600_000, 0, 600_000, false));
    }
}
