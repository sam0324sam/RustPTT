package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TxFrameGateTest {
    private static final long MS = 1_000_000L;

    @Test
    public void armedFramesBeforeTalkOnAreNeverAdmitted() {
        TxFrameGate gate = new TxFrameGate();
        for (int i = 0; i < 100; i++) {
            assertFalse(gate.admit(false, 0L, i * 10 * MS));
        }
    }

    @Test
    public void framesCapturedBeforeTheGateAreDropped() {
        TxFrameGate gate = new TxFrameGate();
        long gateAt = 120 * MS;
        assertFalse(gate.admit(true, gateAt, 100 * MS));
        assertFalse(gate.admit(true, gateAt, 110 * MS));
        assertEquals(2, gate.droppedBeforeGate());
        assertTrue(gate.admit(true, gateAt, 120 * MS));
    }

    @Test
    public void talkOnAheadOfTheToneEndDropsExactlyThePreGateFrames() {
        // The service turns talk on as soon as the tone's end is known, up to ~130 ms before
        // the gate (80 ms track buffer + output latency + tail); the safety net must not open
        // the gate early in that window.
        TxFrameGate gate = new TxFrameGate();
        long gateAt = 1_130 * MS;
        long t = 1_000 * MS;
        int dropped = 0;
        while (t < gateAt) {
            assertFalse(gate.admit(true, gateAt, t));
            dropped++;
            t += 10 * MS;
        }
        assertTrue(dropped < TxFrameGate.MAX_PRE_GATE_DROPS);
        assertTrue(gate.admit(true, gateAt, t));
    }

    @Test
    public void onceOpenAnOlderLookingFrameDoesNotCutSpeech() {
        TxFrameGate gate = new TxFrameGate();
        long gateAt = 120 * MS;
        assertTrue(gate.admit(true, gateAt, 125 * MS));
        // Clock jitter: the next frame's estimate lands before the gate.
        assertTrue(gate.admit(true, gateAt, 119 * MS));
    }

    @Test
    public void talkOffClosesTheGateForTheNextPress() {
        TxFrameGate gate = new TxFrameGate();
        assertTrue(gate.admit(true, 0L, 10 * MS));
        assertFalse(gate.admit(false, 0L, 20 * MS));
        assertFalse(gate.admit(true, 500 * MS, 400 * MS));
        assertEquals(1, gate.droppedBeforeGate());
    }

    @Test
    public void aBrokenClockDelaysSpeechButNeverMutesIt() {
        TxFrameGate gate = new TxFrameGate();
        long gateAt = Long.MAX_VALUE;
        for (int i = 0; i < TxFrameGate.MAX_PRE_GATE_DROPS; i++) {
            assertFalse(gate.admit(true, gateAt, i * 10 * MS));
        }
        assertTrue(gate.admit(true, gateAt, 0L));
    }
}
