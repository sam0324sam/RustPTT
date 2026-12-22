package se.lublin.mumla.telemetry;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import se.lublin.humla.model.HumlaCoreMetrics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TelemetryStoreTest {

    private static final class FakeClock implements TelemetryStore.Clock {
        long elapsedMs = 10_000L;
        long wallMs = 1_700_000_000_000L;

        @Override
        public long elapsedRealtime() {
            return elapsedMs;
        }

        @Override
        public long currentTimeMillis() {
            return wallMs;
        }
    }

    private static final class MemoryMarkerStorage implements TelemetryStore.MarkerStorage {
        boolean alive;
        String version;

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Nullable
        @Override
        public String getVersion() {
            return version;
        }

        @Override
        public void setAlive(boolean alive, @Nullable String versionSha, long timestampMs) {
            this.alive = alive;
            if (versionSha != null) {
                this.version = versionSha;
            }
        }
    }

    private static final class FakeWatchdogDriver implements TelemetryStore.WatchdogDriver {
        boolean started;
        Runnable tick;
        Runnable pendingPong;
        boolean autoReplyPong = true;

        @Override
        public void start(long intervalMs, @NonNull Runnable tick) {
            this.started = true;
            this.tick = tick;
        }

        @Override
        public void stop() {
            this.started = false;
            this.tick = null;
            this.pendingPong = null;
        }

        @Override
        public void postToMain(@NonNull Runnable pong) {
            if (autoReplyPong) {
                pong.run();
            } else {
                pendingPong = pong;
            }
        }
    }

    @Test
    public void ringBufferCapsAtCapacityAndFormatsRecentEvents() {
        FakeClock clock = new FakeClock();
        TelemetryStore store = new TelemetryStore(clock, new MemoryMarkerStorage(), new FakeWatchdogDriver());

        for (int i = 0; i < TelemetryStore.RING_CAPACITY + 25; i++) {
            clock.elapsedMs += 10L;
            store.recordEvent("PTT-301", i, i * 2);
        }

        assertEquals(TelemetryStore.RING_CAPACITY, store.getRecentEventCount());
        String summary = store.formatDiagnosticSummary(null);
        assertTrue(summary.contains("PTT-301(152,304)"));
        assertFalse(summary.contains("PTT-301(0,0)"));
    }

    @Test
    public void detectsDirtyExitMarkerAndRecordsSys402() {
        FakeClock clock = new FakeClock();
        MemoryMarkerStorage storage = new MemoryMarkerStorage();
        storage.alive = true;
        storage.version = "abc1234";

        TelemetryStore store = new TelemetryStore(clock, storage, new FakeWatchdogDriver());
        store.markSessionAlive("def5678");

        assertTrue(store.hadDirtyExit());
        assertEquals("abc1234", store.getLastDirtyVersion());
        assertEquals(1L, store.getCounter("sys_dirty_exit_total"));
        assertTrue(storage.alive);
        assertEquals("def5678", storage.version);

        store.markSessionCleanExit();
        assertFalse(storage.alive);
    }

    @Test
    public void cleanExitDoesNotTriggerDirtyExitOnNextRun() {
        FakeClock clock = new FakeClock();
        MemoryMarkerStorage storage = new MemoryMarkerStorage();

        TelemetryStore firstRun = new TelemetryStore(clock, storage, new FakeWatchdogDriver());
        firstRun.markSessionAlive("sha1");
        firstRun.markSessionCleanExit();

        TelemetryStore secondRun = new TelemetryStore(clock, storage, new FakeWatchdogDriver());
        secondRun.markSessionAlive("sha2");

        assertFalse(secondRun.hadDirtyExit());
        assertEquals(0L, secondRun.getCounter("sys_dirty_exit_total"));
    }

    @Test
    public void watchdogIsRefCountedAndDetectsMainLooperStallSys403() {
        FakeClock clock = new FakeClock();
        FakeWatchdogDriver driver = new FakeWatchdogDriver();
        TelemetryStore store = new TelemetryStore(clock, new MemoryMarkerStorage(), driver);

        store.startMainLooperWatchdog();
        store.startMainLooperWatchdog();
        assertTrue(driver.started);

        // Healthy tick: pong completes immediately
        driver.autoReplyPong = true;
        driver.tick.run();
        assertEquals(0L, store.getCounter("sys_main_looper_stall_total"));

        // Stalled main thread: pong does not execute for 2500ms
        driver.autoReplyPong = false;
        driver.tick.run();
        clock.elapsedMs += 2_500L;
        driver.tick.run();
        assertEquals(1L, store.getCounter("sys_main_looper_stall_total"));
        assertTrue(store.formatDiagnosticSummary(null).contains(TelemetryCodes.EVENT_SYS_MAIN_LOOPER_STALL));

        // Ref-count requires two stops
        store.stopMainLooperWatchdog();
        assertTrue(driver.started);
        store.stopMainLooperWatchdog();
        assertFalse(driver.started);
    }

    @Test
    public void toMetricsJsonIncludesCoreMetricsAndStaysUnder400Bytes() {
        FakeClock clock = new FakeClock();
        TelemetryStore store = new TelemetryStore(clock, new MemoryMarkerStorage(), new FakeWatchdogDriver());

        clock.elapsedMs += 3_600_000L;
        store.incrementCounter("reconnect_attempt_total");
        store.addCounter("disconnect_total", 3L);
        store.addCounter("ptt_granted_total", 120L);
        store.addCounter("ptt_reject_total", 4L);
        store.incrementCounter("fgs_fallback_notif_total");
        store.incrementCounter("sys_dirty_exit_total");
        store.incrementCounter("sys_main_looper_stall_total");
        store.recordLatencyMs("ptt_keydown_to_tx_ms", 42L);
        store.recordLatencyMs("ptt_keydown_to_tx_ms", 58L);

        HumlaCoreMetrics core = new HumlaCoreMetrics(
                35_000L, 40_000L, 28_000L, 30_000L,
                true, 2L, 1L,
                999_999L, 12L, 5L, 1L, 2L,
                888_888L, 3L, 1L,
                4L, 7L, 1L, 1200L, 900L, 6L
        );

        JSONObject json = store.toMetricsJson(core);
        byte[] encoded = json.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue("Metrics JSON must stay under 400 bytes, got " + encoded.length, encoded.length < 400);
        assertEquals(3600L, json.optLong("up"));
        assertEquals(1, json.optInt("udp"));
        assertEquals(40L, json.optLong("tcp_rtt"));
        assertEquals(30L, json.optLong("udp_rtt"));
        assertEquals(50L, json.optLong("ptt_ms"));
        assertEquals(5L, json.optLong("rx_lost"));

        String summary = store.formatDiagnosticSummary(core);
        assertTrue(summary.contains("HumlaCore: udp=true"));
        assertTrue(summary.contains("CryptRx: good=999999"));
        assertTrue(summary.contains("ptt_keydown_to_tx_ms"));
    }
}
