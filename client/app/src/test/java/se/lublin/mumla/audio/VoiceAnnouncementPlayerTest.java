package se.lublin.mumla.audio;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import se.lublin.humla.audio.NativeAudio;

public class VoiceAnnouncementPlayerTest {

    @Test
    public void decodesRealMop1OpusResourceToPcm16() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        Path sample = Paths.get("src/main/res/raw/battery_5.opus");
        if (!Files.exists(sample)) {
            sample = Paths.get("client/app/src/main/res/raw/battery_5.opus");
        }
        Assert.assertTrue("Expected battery_5.opus to exist", Files.exists(sample));

        byte[] raw = Files.readAllBytes(sample);
        Assert.assertTrue(raw.length > 8);
        long expectedSamples = (raw[4] & 0xFFL)
                | ((raw[5] & 0xFFL) << 8)
                | ((raw[6] & 0xFFL) << 16)
                | ((raw[7] & 0xFFL) << 24);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VoiceAnnouncementPlayer.appendPcmData(raw, out);
        byte[] pcm = out.toByteArray();
        Assert.assertEquals(expectedSamples * 2L, pcm.length);
    }

    @Test
    public void keepsLegacyRiffWaveCompatibility() {
        byte[] wav = new byte[]{
                'R', 'I', 'F', 'F', 40, 0, 0, 0,
                'W', 'A', 'V', 'E',
                'd', 'a', 't', 'a', 4, 0, 0, 0,
                1, 2, 3, 4
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VoiceAnnouncementPlayer.appendPcmData(wav, out);
        Assert.assertArrayEquals(new byte[]{1, 2, 3, 4}, out.toByteArray());
    }
}
