package se.lublin.humla.protocol;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.exception.AudioException;
import se.lublin.humla.exception.AudioInitializationException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

/** {@link AudioHandler#startAudio}: a failed start leaves nothing running. */
public class AudioHandlerStartTest {

    /** Stands in for the record thread: started by the input step, stopped by the release. */
    private static final class FakeRecorder {
        boolean running;
    }

    @Test
    public void outputFailureStopsTheStartedInputBeforeRethrowing() {
        FakeRecorder recorder = new FakeRecorder();
        List<String> order = new ArrayList<>();
        AudioInitializationException failure =
                new AudioInitializationException("Native RX mixer unavailable");
        try {
            AudioHandler.startAudio(
                    () -> {
                        order.add("input");
                        recorder.running = true;
                    },
                    () -> {
                        order.add("output");
                        throw failure;
                    },
                    () -> {
                        order.add("release");
                        recorder.running = false;
                    });
            fail("expected the output failure");
        } catch (AudioException e) {
            assertSame(failure, e);
        }
        assertEquals(List.of("input", "output", "release"), order);
        assertEquals(false, recorder.running);
    }

    @Test
    public void runtimeFailureInOutputAlsoReleases() throws AudioException {
        FakeRecorder recorder = new FakeRecorder();
        IllegalStateException failure = new IllegalStateException("native lib missing");
        try {
            AudioHandler.startAudio(
                    () -> recorder.running = true,
                    () -> {
                        throw failure;
                    },
                    () -> recorder.running = false);
            fail("expected the output failure");
        } catch (IllegalStateException e) {
            assertSame(failure, e);
        }
        assertEquals(false, recorder.running);
    }

    @Test
    public void releaseFailureIsSuppressedNotLost() {
        AudioInitializationException failure = new AudioInitializationException("no output");
        RuntimeException cleanup = new RuntimeException("cleanup");
        try {
            AudioHandler.startAudio(
                    () -> { },
                    () -> {
                        throw failure;
                    },
                    () -> {
                        throw cleanup;
                    });
            fail("expected the output failure");
        } catch (AudioException e) {
            assertSame(failure, e);
            assertEquals(1, e.getSuppressed().length);
            assertSame(cleanup, e.getSuppressed()[0]);
        }
    }

    @Test
    public void successfulStartDoesNotRelease() throws AudioException {
        List<String> order = new ArrayList<>();
        AudioHandler.startAudio(
                () -> order.add("input"),
                () -> order.add("output"),
                () -> order.add("release"));
        assertEquals(List.of("input", "output"), order);
    }
}
