package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class IpTimezoneCacheTest {
    private static final long H = 3_600_000L;

    @Test
    public void looksUpOnceThenUsesTheAnswerForADay() {
        IpTimezoneCache c = new IpTimezoneCache();
        assertTrue(c.needsLookup(0));
        c.onLookup(0, "Asia/Hong_Kong");
        assertEquals("Asia/Hong_Kong", c.timezone());
        assertFalse(c.needsLookup(H));          // the hourly alarm: no network
        assertFalse(c.needsLookup(23 * H));
        assertTrue(c.needsLookup(24 * H));      // a daily refresh in case the network never changed
    }

    @Test
    public void aNetworkChangeLooksUpAgain() {
        IpTimezoneCache c = new IpTimezoneCache();
        c.onLookup(0, "Asia/Taipei");
        c.onNetworkChanged();
        assertTrue(c.needsLookup(H));
        c.onLookup(H, "Asia/Shanghai");
        assertFalse(c.needsLookup(2 * H));
        assertEquals("Asia/Shanghai", c.timezone());
    }

    @Test
    public void aFailedLookupKeepsTheLastAnswerAndRetriesAfterSixHours() {
        IpTimezoneCache c = new IpTimezoneCache();
        c.onLookup(0, "Asia/Taipei");
        c.onNetworkChanged();
        c.onLookup(H, null);
        assertEquals("Asia/Taipei", c.timezone());
        assertFalse(c.needsLookup(2 * H));
        assertTrue(c.needsLookup(7 * H));
    }

    @Test
    public void neverAnsweredRetriesAfterSixHoursToo() {
        IpTimezoneCache c = new IpTimezoneCache();
        c.onLookup(0, null);
        assertNull(c.timezone());
        assertFalse(c.needsLookup(5 * H));
        assertTrue(c.needsLookup(6 * H));
    }
}
