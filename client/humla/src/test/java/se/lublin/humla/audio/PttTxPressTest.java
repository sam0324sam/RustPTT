package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PttTxPressTest {
    private static final long MS = 1_000_000L;

    @Test
    public void coldMicBecomesReadyOnItsFirstFrameOnly() {
        PttTxPress press = new PttTxPress(1_000 * MS, 1_002 * MS);
        assertFalse(press.onArm(false));
        assertFalse(press.isMicReady());
        assertTrue(press.onFrame(1_090 * MS));
        assertFalse(press.onFrame(1_100 * MS)); // later frames do not re-trigger
        assertEquals(1_090 * MS, press.micReadyNanos());
    }

    @Test
    public void warmMicIsReadyAtTheArm() {
        PttTxPress press = new PttTxPress(1_000 * MS, 1_002 * MS);
        assertTrue(press.onArm(true));
        assertEquals(1_002 * MS, press.micReadyNanos());
        assertFalse(press.onFrame(1_010 * MS));
        assertTrue(press.summary().contains("micReady=2(warm)"));
    }

    @Test
    public void micReadyTimesOut() {
        PttTxPress press = new PttTxPress(1_000 * MS, 1_000 * MS);
        press.onArm(false);
        long limit = 1_000 * MS + PttTxPress.MIC_READY_TIMEOUT_NANOS;
        assertFalse(press.isMicReadyOverdue(limit - 1));
        assertTrue(press.isMicReadyOverdue(limit));
        press.onFrame(limit - 1);
        assertFalse(press.isMicReadyOverdue(limit + 1));
    }

    @Test
    public void acceptanceHoldsWhenTheMicLeadsTheBeep() {
        PttTxPress press = new PttTxPress(0L, 1 * MS);
        press.onArm(false);
        press.onFrame(80 * MS);
        press.onToneQueued(81 * MS);
        press.onBeepPresented(140 * MS, 190 * MS, "timestamp");
        press.onGate(190 * MS, "tone end");
        press.onFirstEncoded(190 * MS, 260 * MS, 8, false);
        press.onPacketSent(262 * MS);
        press.onQueueHighWater(0);
        press.onRelease(900 * MS);
        assertTrue(press.micReadyBeforeBeep());
        assertEquals(Long.valueOf(0L), press.gateMinusBeepEndMs());
        String line = press.summary();
        assertTrue(line, line.contains("micReady=80"));
        assertTrue(line, line.contains("beep=140..190(timestamp)"));
        assertTrue(line, line.contains("gate=190(tone end)"));
        assertTrue(line, line.contains("firstPacket=262"));
        assertTrue(line, line.contains("micBeforeBeep=yes"));
    }

    @Test
    public void earlyGateIsNegative() {
        PttTxPress press = new PttTxPress(0L, 0L);
        press.onBeepPresented(100 * MS, 150 * MS, "default");
        press.onGate(145 * MS, "timer");
        assertEquals(Long.valueOf(-5L), press.gateMinusBeepEndMs());
    }

    @Test
    public void quickTapReleasedBeforeTheMicSendsNothing() {
        PttTxPress press = new PttTxPress(0L, 1 * MS);
        press.onArm(false);
        press.onRelease(40 * MS);
        assertFalse(press.hasEncoded());
        assertNull(press.gateMinusBeepEndMs());
        String line = press.summary();
        assertTrue(line, line.contains("firstEncoded=-"));
        assertTrue(line, line.contains("micBeforeBeep=-"));
        assertTrue(line, line.contains("released=40"));
    }

    @Test
    public void quickTapReleasedAfterTheBeepBeforeTheGateSendsNothing() {
        PttTxPress press = new PttTxPress(0L, 0L);
        press.onArm(false);
        press.onFrame(70 * MS);
        press.onToneQueued(70 * MS);
        press.onBeepPresented(120 * MS, 170 * MS, "timestamp");
        press.onRelease(150 * MS);
        assertFalse(press.hasEncoded());
        assertTrue(press.micReadyBeforeBeep());
        assertTrue(press.summary().contains("firstPacket=-"));
    }

    @Test
    public void micAfterTheBeepFailsTheAcceptance() {
        PttTxPress press = new PttTxPress(0L, 0L);
        press.onArm(false);
        press.onFrame(200 * MS);
        press.onBeepPresented(100 * MS, 150 * MS, "timestamp");
        assertFalse(press.micReadyBeforeBeep());
        assertTrue(press.summary().contains("micBeforeBeep=NO"));
    }

    @Test
    public void firstEncodedAndQueueMarkKeepTheirFirstAndMaxValues() {
        PttTxPress press = new PttTxPress(0L, 0L);
        press.onFirstEncoded(100 * MS, 200 * MS, 10, false);
        press.onFirstEncoded(300 * MS, 400 * MS, 1, true);
        press.onQueueHighWater(12);
        press.onQueueHighWater(3);
        String line = press.summary();
        assertTrue(line, line.contains("firstEncoded=200(capture 100, backlog 10 frames)"));
        assertTrue(line, line.contains("queueHWM=12"));
    }

    @Test
    public void onlyItsOwnToneEndCounts() {
        PttTxPress press = new PttTxPress(0L, 0L);
        assertFalse(press.isOwnTone(-1L)); // no tone queued yet
        press.onToneQueued(80 * MS, 7L);
        assertTrue(press.isOwnTone(7L));
        assertFalse(press.isOwnTone(6L)); // the previous press's beep ending late
        assertEquals(7L, press.toneOrdinal());
    }

    @Test
    public void theSummaryIsClaimedOnlyOnce() {
        PttTxPress p = new PttTxPress(0L, 0L);
        org.junit.Assert.assertTrue(p.claimSummaryLog());
        org.junit.Assert.assertFalse(p.claimSummaryLog());
    }
}
