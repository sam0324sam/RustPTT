package se.lublin.humla;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class AudioExtrasTest {

    @Test
    public void nonAudioExtrasDoNotRebuildAudio() {
        // Rebuilding the AudioHandler cuts off voice that is playing.
        assertFalse(HumlaService.touchesAudio(Arrays.asList(
                HumlaService.EXTRAS_AUTO_RECONNECT,
                HumlaService.EXTRAS_CELLULAR_TCP_STANDBY,
                HumlaService.EXTRAS_ACCESS_TOKENS,
                HumlaService.EXTRAS_RUSTPTT_ROLE,
                HumlaService.EXTRAS_DETECTION_THRESHOLD)));
        assertFalse(HumlaService.touchesAudio(Collections.<String>emptySet()));
        assertFalse(HumlaService.touchesAudio(null));
    }

    @Test
    public void audioExtrasRebuildAudio() {
        for (String key : new String[] {
                HumlaService.EXTRAS_AMPLITUDE_BOOST,
                HumlaService.EXTRAS_TRANSMIT_MODE,
                HumlaService.EXTRAS_INPUT_RATE,
                HumlaService.EXTRAS_INPUT_QUALITY,
                HumlaService.EXTRAS_AUDIO_SOURCE,
                HumlaService.EXTRAS_AUDIO_STREAM,
                HumlaService.EXTRAS_FRAMES_PER_PACKET,
                HumlaService.EXTRAS_HALF_DUPLEX,
                HumlaService.EXTRAS_ENABLE_PREPROCESSOR,
                HumlaService.EXTRAS_ECHO_CANCELLATION_METHOD}) {
            assertTrue(key, HumlaService.touchesAudio(Arrays.asList(
                    HumlaService.EXTRAS_AUTO_RECONNECT, key)));
        }
    }
}
