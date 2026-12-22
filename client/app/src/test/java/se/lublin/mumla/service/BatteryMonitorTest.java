package se.lublin.mumla.service;

import androidx.annotation.NonNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BatteryMonitorTest {

    private static final class VirtualClockAndScheduler implements BatteryMonitor.Clock, BatteryMonitor.Scheduler {
        long nowMs = 1_000L;
        private final List<ScheduledTask> tasks = new ArrayList<>();

        private static final class ScheduledTask {
            final Runnable runnable;
            final long runAtMs;

            ScheduledTask(Runnable runnable, long runAtMs) {
                this.runnable = runnable;
                this.runAtMs = runAtMs;
            }
        }

        @Override
        public long elapsedRealtime() {
            return nowMs;
        }

        @Override
        public void postDelayed(@NonNull Runnable r, long delayMs) {
            tasks.add(new ScheduledTask(r, nowMs + delayMs));
        }

        @Override
        public void removeCallbacks(@NonNull Runnable r) {
            Iterator<ScheduledTask> it = tasks.iterator();
            while (it.hasNext()) {
                if (it.next().runnable == r) {
                    it.remove();
                }
            }
        }

        void advanceBy(long deltaMs) {
            long target = nowMs + deltaMs;
            while (true) {
                ScheduledTask next = null;
                for (ScheduledTask t : tasks) {
                    if (t.runAtMs <= target && (next == null || t.runAtMs < next.runAtMs)) {
                        next = t;
                    }
                }
                if (next == null) {
                    break;
                }
                tasks.remove(next);
                nowMs = next.runAtMs;
                next.runnable.run();
            }
            nowMs = target;
        }
    }

    private static final class RecordingListener implements BatteryMonitor.Listener {
        boolean talking = false;
        final List<Integer> announcedThresholds = new ArrayList<>();
        final List<Integer> announcedResIds = new ArrayList<>();

        @Override
        public void onBatteryStatusChanged(@NonNull BatteryMonitor.Snapshot snapshot) {
        }

        @Override
        public boolean isTalking() {
            return talking;
        }

        @Override
        public void onAnnounceThreshold(int threshold, int audioResId, @NonNull BatteryMonitor.Snapshot snapshot) {
            announcedThresholds.add(threshold);
            announcedResIds.add(audioResId);
        }
    }

    @Test
    public void normalDischargeAnnouncesAfterDebounceAndCollapsesSkippedThresholds() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(89, 4100, false));
        assertTrue(listener.announcedThresholds.isEmpty());

        // Jump across 80% and 60% -> should collapse to single 60% after 10s debounce
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(55, 3850, false));
        env.advanceBy(9_000L);
        assertTrue(listener.announcedThresholds.isEmpty());

        env.advanceBy(1_500L);
        assertEquals(1, listener.announcedThresholds.size());
        assertEquals(Integer.valueOf(60), listener.announcedThresholds.get(0));
        assertTrue(listener.announcedResIds.get(0) != 0);
    }

    @Test
    public void voltageSagRecoveryCancelsPendingDebounce() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(65, 3900, false));
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(59, 3780, false));
        env.advanceBy(5_000L);

        // Recovers above 60 + 2% hysteresis
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(63, 3890, false));
        env.advanceBy(10_000L);
        assertTrue(listener.announcedThresholds.isEmpty());
    }

    @Test
    public void criticalThresholdsAnnounceImmediatelyWithoutDebounce() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(15, 3600, false));
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(10, 3500, false));

        assertEquals(1, listener.announcedThresholds.size());
        assertEquals(Integer.valueOf(10), listener.announcedThresholds.get(0));
    }

    @Test
    public void defersAnnouncementDuringPttAndFlushesOnTalkEnded() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(15, 3600, false));
        listener.talking = true;
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(10, 3500, false));
        assertTrue(listener.announcedThresholds.isEmpty());

        listener.talking = false;
        monitor.onTalkEnded();
        env.advanceBy(500L);
        assertEquals(1, listener.announcedThresholds.size());
        assertEquals(Integer.valueOf(10), listener.announcedThresholds.get(0));
    }

    @Test
    public void unplugAbove20EntersSettleWindowAndRebaselinesSilently() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(85, 4200, true));
        // Unplug at 82%, then voltage settles to 74% within 75s window -> re-baseline silently
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(82, 4120, false));
        env.advanceBy(10_000L);
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(74, 4000, false));
        env.advanceBy(70_000L);
        assertTrue(listener.announcedThresholds.isEmpty());
    }

    @Test
    public void unplugAt18PercentDoesNotSwallow20PercentAlert() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(18, 3750, true));
        // Unplug while already <= 20% -> must bypass settle window and announce 20%
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(18, 3680, false));
        env.advanceBy(10_500L);

        assertEquals(1, listener.announcedThresholds.size());
        assertEquals(Integer.valueOf(20), listener.announcedThresholds.get(0));
    }

    @Test
    public void unplugAt8PercentAnnounces10PercentImmediately() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(8, 3580, true));
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(8, 3490, false));

        assertEquals(1, listener.announcedThresholds.size());
        assertEquals(Integer.valueOf(10), listener.announcedThresholds.get(0));
    }

    @Test
    public void pluggingChargerInCancelsPendingAndDeferredAlerts() {
        VirtualClockAndScheduler env = new VirtualClockAndScheduler();
        RecordingListener listener = new RecordingListener();
        BatteryMonitor monitor = new BatteryMonitor(null, env, env, listener);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(25, 3700, false));
        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(19, 3620, false));
        env.advanceBy(4_000L);

        monitor.onBatteryUpdate(new BatteryMonitor.Snapshot(20, 3900, true));
        env.advanceBy(20_000L);
        assertTrue(listener.announcedThresholds.isEmpty());
    }
}
