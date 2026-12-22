package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

public class SpurtLevelMeterTest {
    private static final int RATE = 8000; // 4000 samples per 500 ms window

    @Test
    public void reportsTenWindowsThenStops() {
        SpurtLevelMeter m = new SpurtLevelMeter("TX", RATE);
        m.start();
        short[] silence = new short[4000];
        short[] loud = new short[4000];
        Arrays.fill(loud, (short) 16384);
        String line = null;
        for (int w = 0; w < 10; w++) {
            String r = m.feed(w < 6 ? silence : loud, 4000);
            if (w < 9) {
                assertNull(r);
            } else {
                line = r;
            }
        }
        assertTrue(line, line.startsWith("TX spurt 1 peak/rms dBFS per 500 ms:"));
        assertTrue(line, line.contains(" 0-500ms=-inf/-inf"));
        assertTrue(line, line.contains(" 4500-5000ms=-6.0/-6.0"));
        assertFalse(m.isActive());
        assertNull(m.feed(loud, 4000));
    }

    @Test
    public void anEarlyEndReportsThePartialWindow() {
        SpurtLevelMeter m = new SpurtLevelMeter("RX", RATE);
        m.start();
        short[] frame = new short[2000];
        Arrays.fill(frame, (short) -32768);
        m.feed(frame, 2000);
        assertEquals("RX spurt 1 peak/rms dBFS per 500 ms: 0-250ms=0.0/0.0", m.end());
        assertNull(m.end());
    }

    @Test
    public void nothingMeasuredReportsNothing() {
        SpurtLevelMeter m = new SpurtLevelMeter("RX", RATE);
        assertNull(m.end());
        m.start();
        assertNull(m.end());
    }
}
