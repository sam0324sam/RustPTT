package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RxUdpPingTest {
    @Test
    public void pingsWhileAnyRemoteSessionTalks() {
        RxUdpPing p = new RxUdpPing();
        assertFalse(p.active(0));
        assertTrue(p.onTalkState(5, true, 0));
        assertTrue(p.onTalkState(7, true, 100));
        assertTrue(p.active(1000));
        assertTrue(p.onTalkState(5, false, 1500));
        assertTrue(p.active(2000));
        assertFalse(p.onTalkState(7, false, 2500));
        assertFalse(p.active(3000));
    }

    @Test
    public void aRepeatedTalkingUpdateKeepsTheFirstStartTime() {
        RxUdpPing p = new RxUdpPing();
        p.onTalkState(5, true, 0);
        p.onTalkState(5, true, 60_000);
        assertTrue(p.active(RxUdpPing.MAX_TALK_MS));
        assertFalse(p.active(RxUdpPing.MAX_TALK_MS + 1));
    }

    @Test
    public void aStuckTalkStateStopsThePingsAfterTheCap() {
        RxUdpPing p = new RxUdpPing();
        p.onTalkState(5, true, 0);
        p.onTalkState(9, true, 50_000);
        assertTrue(p.active(RxUdpPing.MAX_TALK_MS + 1)); // 9 still within its cap
        assertFalse(p.active(50_000 + RxUdpPing.MAX_TALK_MS + 1));
    }

    @Test
    public void resetForgetsEveryone() {
        RxUdpPing p = new RxUdpPing();
        p.onTalkState(5, true, 0);
        p.reset();
        assertFalse(p.active(1));
    }
}
