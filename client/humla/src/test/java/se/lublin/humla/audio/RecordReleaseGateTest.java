package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class RecordReleaseGateTest {
    private RecordReleaseGate g;

    @Before
    public void setUp() {
        g = new RecordReleaseGate();
    }

    @Test
    public void neverStartedShutdownReleases() {
        assertTrue(g.shutdownMayRelease());
    }

    @Test
    public void threadExitedFirstShutdownReleases() {
        g.threadStarted();
        assertFalse(g.threadExitingMustRelease());
        assertTrue(g.shutdownMayRelease());
    }

    @Test
    public void threadStillRunningThreadReleasesOnExit() {
        g.threadStarted();
        assertFalse(g.shutdownMayRelease());
        assertTrue(g.threadExitingMustRelease());
    }

    @Test
    public void exactlyOneReleaserUnderRace() throws Exception {
        final CyclicBarrier barrier = new CyclicBarrier(2);
        final AtomicReference<RecordReleaseGate> current = new AtomicReference<>();
        final AtomicBoolean exitResult = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final int rounds = 10_000;

        Thread exiter = new Thread(() -> {
            try {
                for (int i = 0; i < rounds; i++) {
                    barrier.await(10, TimeUnit.SECONDS);               // round set up by the main thread
                    exitResult.set(current.get().threadExitingMustRelease());
                    barrier.await(10, TimeUnit.SECONDS);               // round finished
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "gate-race-exiter");
        exiter.setDaemon(true); // never block the test JVM if an assertion aborts the loop
        exiter.start();

        for (int i = 0; i < rounds; i++) {
            RecordReleaseGate gate = new RecordReleaseGate();
            gate.threadStarted();
            current.set(gate);
            barrier.await(10, TimeUnit.SECONDS);
            boolean shutdownReleases = gate.shutdownMayRelease();
            barrier.await(10, TimeUnit.SECONDS);
            assertTrue("round " + i + ": exactly one releaser",
                    shutdownReleases ^ exitResult.get());
        }
        exiter.join();
        assertEquals(null, failure.get());
    }
}
