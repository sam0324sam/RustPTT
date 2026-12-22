package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

public class LivenessProberTest {

    @Test
    public void pongProbeTearsDownOnlyWithoutAPong() {
        FakeLink link = new FakeLink();
        LivenessProber prober = new LivenessProber(link);
        prober.probePongOrReconnect(3000);
        link.scheduler.runNow();
        assertEquals(List.of("burst"), link.sent);
        link.scheduler.fireTimeout(0);
        assertEquals(List.of("Network switch ping probe timed out"), link.failures);

        prober.probePongOrReconnect(3000);
        prober.onPong();
        link.scheduler.fireTimeout(1);
        assertEquals(1, link.failures.size());
    }

    @Test
    public void aNewerPongProbeCancelsTheOlderTimeout() {
        FakeLink link = new FakeLink();
        LivenessProber prober = new LivenessProber(link);
        prober.probePongOrReconnect(3000);
        prober.probePongOrReconnect(3000);
        assertTrue(link.scheduler.timeout(0).isCancelled());
    }

    @Test
    public void pingAndAwaitPongReturnsMinusOneWhenNotSyncedOrSilent() throws Exception {
        FakeLink link = new FakeLink();
        link.realClock = true;
        LivenessProber prober = new LivenessProber(link);
        link.synced = false;
        assertEquals(-1L, prober.pingAndAwaitPong(20));
        link.synced = true;
        assertEquals(-1L, prober.pingAndAwaitPong(20));
        link.scheduler.runNow();
        assertEquals(List.of("tcp"), link.sent);
    }

    @Test
    public void pingAndAwaitPongReturnsOnThePong() throws Exception {
        FakeLink link = new FakeLink();
        link.realClock = true;
        LivenessProber prober = new LivenessProber(link);
        Thread ponger = new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException ignored) {
            }
            prober.onPong();
        });
        ponger.start();
        long rtt = prober.pingAndAwaitPong(5000);
        ponger.join();
        assertTrue("rtt " + rtt, rtt >= 0 && rtt < 5000);
    }

    private static final class FakeScheduler implements LivenessProber.Scheduler {
        final List<Runnable> tasks = new ArrayList<>();
        final List<FutureTask<?>> timeouts = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        @Override
        public Future<?> schedule(Runnable task, long delayMs) {
            FutureTask<?> f = new FutureTask<>(task, null);
            timeouts.add(f);
            return f;
        }

        void runNow() {
            for (Runnable r : new ArrayList<>(tasks)) {
                r.run();
            }
            tasks.clear();
        }

        FutureTask<?> timeout(int i) {
            return timeouts.get(i);
        }

        void fireTimeout(int i) {
            timeouts.get(i).run(); // a cancelled FutureTask does not run
        }
    }

    private static final class FakeLink implements LivenessProber.Link {
        boolean connected = true;
        boolean synced = true;
        boolean realClock;
        long nowMs = 1000;
        final FakeScheduler scheduler = new FakeScheduler();
        final List<String> sent = new ArrayList<>();
        final List<String> failures = new ArrayList<>();

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public boolean isConnectedAndSynced() {
            return connected && synced;
        }

        @Override
        public LivenessProber.Scheduler scheduler() {
            return scheduler;
        }

        @Override
        public long elapsedUs() {
            return 7L;
        }

        @Override
        public long nowMs() {
            return realClock ? System.nanoTime() / 1_000_000L : nowMs;
        }

        @Override
        public void sendPingBurst(long nowUs) {
            sent.add("burst");
        }

        @Override
        public void sendTcpPing(long nowUs) {
            sent.add("tcp");
        }

        @Override
        public void failProbe(String reason) {
            failures.add(reason);
        }
    }
}
