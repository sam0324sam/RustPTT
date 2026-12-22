package se.lublin.mumla.telemetry;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The server and its dashboards grep these strings; a rename would silently break them. */
public class TelemetryCodesTest {

    @Test
    public void pttEventCodesKeepTheirValues() {
        assertEquals("PTT-301", TelemetryCodes.PTT_REJECT_NOT_CONNECTED);
        assertEquals("PTT-302", TelemetryCodes.PTT_REJECT_FLOOR_BUSY);
        assertEquals("PTT-303", TelemetryCodes.PTT_FLOOR_YIELD);
        assertEquals("PTT-304", TelemetryCodes.PTT_TOT_CUTOFF);
        assertEquals("PTT-305", TelemetryCodes.PTT_KEY_MONITOR_RESTART);
        assertEquals("PTT-306", TelemetryCodes.PTT_DUPLICATE);
    }

    @Test
    public void pttCountersAndLatenciesKeepTheirValues() {
        assertEquals("logcat_monitor_restart_total", TelemetryCodes.LOGCAT_MONITOR_RESTART_TOTAL);
        assertEquals("ptt_duplicate_deduped_total", TelemetryCodes.PTT_DUPLICATE_DEDUPED_TOTAL);
        assertEquals("ptt_floor_yield_total", TelemetryCodes.PTT_FLOOR_YIELD_TOTAL);
        assertEquals("ptt_granted_total", TelemetryCodes.PTT_GRANTED_TOTAL);
        assertEquals("ptt_mic_failed_total", TelemetryCodes.PTT_MIC_FAILED_TOTAL);
        assertEquals("ptt_reject_total", TelemetryCodes.PTT_REJECT_TOTAL);
        assertEquals("ptt_server_down_total", TelemetryCodes.PTT_SERVER_DOWN_TOTAL);
        assertEquals("ptt_tot_cutoff_total", TelemetryCodes.PTT_TOT_CUTOFF_TOTAL);
        assertEquals("ptt_keydown_to_tx_ms", TelemetryCodes.PTT_KEYDOWN_TO_TX_MS);
        assertEquals("ptt_liveness_probe_ms", TelemetryCodes.PTT_LIVENESS_PROBE_MS);
    }
}
