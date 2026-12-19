package se.lublin.humla.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UdpStartGuardTest {
    @Test
    public void secondStartOnSameConnectionIsRefused() {
        UdpStartGuard g = new UdpStartGuard();
        assertTrue(g.tryStart());
        assertFalse(g.tryStart());
    }

    @Test
    public void newConnectionAllowsStartAgain() {
        UdpStartGuard g = new UdpStartGuard();
        assertTrue(g.tryStart());
        g.reset();
        assertTrue(g.tryStart());
    }
}
