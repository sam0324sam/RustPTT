package se.lublin.humla.test;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.RxEngineNative;
import se.lublin.humla.audio.encoder.OpusEncoder;
import se.lublin.humla.audio.encoder.ResamplingEncoder;
import se.lublin.humla.protocol.AudioHandler;

public class NativeAudioTest {

    private static short[] synthSine(int len, double sampleRate, double freqHz, double amp) {
        short[] pcm = new short[len];
        for (int i = 0; i < len; i++) {
            double theta = 2.0 * Math.PI * freqHz * i / sampleRate;
            pcm[i] = (short) (Math.sin(theta) * amp);
        }
        return pcm;
    }

    @Test
    public void resamplingEncoderProducesValidOpus() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        int frameSize = AudioHandler.FRAME_SIZE;
        OpusEncoder baseOpus2 = new OpusEncoder(AudioHandler.SAMPLE_RATE, 1, frameSize, 1, 32000, 1024);
        ResamplingEncoder rs = new ResamplingEncoder(baseOpus2, 1, 16000, frameSize, AudioHandler.SAMPLE_RATE);
        try {
            short[] frame16k = synthSine(160, 16000.0, 440.0, 10000.0);
            int len = rs.encode(frame16k, 160);
            Assert.assertTrue(len > 2);
            byte[] pkt = new byte[1024];
            Assert.assertTrue(rs.writeVoicePacket(0, 0, pkt) > 4);
        } finally {
            rs.destroy();
        }
    }

    @Test
    public void fusedTxPipelineAndUdpHeaderParseWorkViaJni() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        OpusEncoder fused = new OpusEncoder(
                AudioHandler.SAMPLE_RATE, 1, AudioHandler.FRAME_SIZE, 2, 32000, 1024);
        try {
            short[] frame = synthSine(AudioHandler.FRAME_SIZE, AudioHandler.SAMPLE_RATE, 440.0, 8000.0);
            Assert.assertEquals(0, fused.encode(frame, AudioHandler.FRAME_SIZE));
            int encoded = fused.encode(frame, AudioHandler.FRAME_SIZE);
            Assert.assertTrue(encoded > 2);
            Assert.assertTrue(fused.isReady());
            byte[] pkt = new byte[1024];
            int pktLen = fused.writeVoicePacket(3, 300, pkt);
            // UDPVoiceOpus header with target 3, then seq 300 as a 2-byte varint.
            Assert.assertTrue(pktLen > encoded + 3);
            Assert.assertEquals((byte) 0x83, pkt[0]);
            Assert.assertEquals((byte) 0x81, pkt[1]);
            Assert.assertEquals((byte) 0x2C, pkt[2]);
            Assert.assertFalse(fused.isReady());
            Assert.assertEquals(32000, fused.getBitrate());
        } finally {
            fused.destroy();
        }

        byte[] udpPkt = new byte[]{0x20, 0x2A, (byte) 0x81, 0x2C, 0x11, 0x22};
        long[] meta = new long[3];
        Assert.assertTrue(RxEngineNative.parseUdpVoiceHeader(udpPkt, udpPkt.length, meta));
        Assert.assertEquals(42L, meta[0]);
        Assert.assertEquals(300L, meta[1]);
        Assert.assertEquals(4L, meta[2]);
    }

    @Test
    public void rxMixerDecodesPacketAndEmitsTalkEventsViaJni() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long rxHandle = RxEngineNative.rxMixerCreate(AudioHandler.FRAME_SIZE * 2);
        Assert.assertTrue(rxHandle != 0L);
        try {
            OpusEncoder fused = new OpusEncoder(
                    AudioHandler.SAMPLE_RATE, 1, AudioHandler.FRAME_SIZE, 2, 32000, 1024);
            try {
                short[] frame = synthSine(AudioHandler.FRAME_SIZE, AudioHandler.SAMPLE_RATE, 440.0, 8000.0);
                Assert.assertEquals(0, fused.encode(frame, AudioHandler.FRAME_SIZE));
                Assert.assertTrue(fused.encode(frame, AudioHandler.FRAME_SIZE) > 2);
                byte[] pkt = new byte[1024];
                int pktLen = fused.writeVoicePacket(0, 0, pkt);
                // Header byte and the 1-byte seq 0 come first; the mixer takes what follows.
                byte[] payload = java.util.Arrays.copyOfRange(pkt, 2, pktLen);

                RxEngineNative.rxMixerPushPacket(rxHandle, 9, 0, 0, payload, 0, payload.length);
                short[] outPcm = new short[AudioHandler.FRAME_SIZE * 2];
                int[] events = new int[32];
                long[] stats = new long[2];
                int eventCount = RxEngineNative.rxMixerMixFrame(
                        rxHandle, outPcm, outPcm.length, events, stats);
                Assert.assertTrue(eventCount >= 1);
                Assert.assertEquals(9, events[0]);
                Assert.assertEquals(0, events[1]);
                boolean nonZero = false;
                for (short s : outPcm) {
                    if (s != 0) {
                        nonZero = true;
                        break;
                    }
                }
                Assert.assertTrue("Expected non-zero mixed PCM output", nonZero);
            } finally {
                fused.destroy();
            }
        } finally {
            RxEngineNative.rxMixerDestroy(rxHandle);
        }
    }

    @Test
    public void theLastWordsAreReplayedAfterTheirMixerIsGone() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        short[] pcm = new short[RxEngineNative.REPLAY_MAX_SAMPLES];
        long mixer = RxEngineNative.rxMixerCreate(960);
        OpusEncoder opus = new OpusEncoder(
                AudioHandler.SAMPLE_RATE, 1, AudioHandler.FRAME_SIZE, 1, 32000, 1024);
        try {
            short[] frame = synthSine(AudioHandler.FRAME_SIZE, AudioHandler.SAMPLE_RATE, 440.0, 8000.0);
            byte[] pkt = new byte[1024];
            for (int seq = 0; seq < 10; seq++) {
                opus.encode(frame, AudioHandler.FRAME_SIZE);
                int len = opus.writeVoicePacket(0, 0, pkt);
                byte[] payload = Arrays.copyOfRange(pkt, 2, len);
                RxEngineNative.rxMixerPushPacket(mixer, 9, 0, seq, payload, 0, payload.length);
            }
            Assert.assertEquals("still talking", RxEngineNative.REPLAY_LIVE, RxEngineNative.replayOpen());
        } finally {
            opus.destroy();
            RxEngineNative.rxMixerDestroy(mixer);
        }

        Thread.sleep(600); // no terminator came
        long replay = RxEngineNative.replayOpen();
        Assert.assertTrue(replay > 0L);
        int samples = 0;
        int n;
        while ((n = RxEngineNative.replayRead(replay, pcm)) > 0) {
            samples += n;
        }
        Assert.assertEquals(RxEngineNative.REPLAY_DONE, n);
        Assert.assertEquals(10 * AudioHandler.FRAME_SIZE, samples);
        RxEngineNative.replayClose(replay);
        Assert.assertEquals("closed", RxEngineNative.REPLAY_INTERRUPTED, RxEngineNative.replayRead(replay, pcm));
    }

    private static byte[] ivStartingWith(int first) {
        byte[] iv = new byte[16];
        iv[0] = (byte) first;
        return iv;
    }

    @Test
    public void staleRxMixerHandleIsRejectedAfterTheSlotIsReused() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long old = RxEngineNative.rxMixerCreate(480);
        Assert.assertNotEquals(0L, old);
        Assert.assertTrue(RxEngineNative.rxMixerPlayLocalTone(old, RxEngineNative.RX_LOCAL_TONE_START));
        RxEngineNative.rxMixerDestroy(old);

        long fresh = RxEngineNative.rxMixerCreate(480);
        try {
            Assert.assertNotEquals(0L, fresh);
            Assert.assertNotEquals("a reused slot gets a new generation", old, fresh);
            Assert.assertFalse("the destroyed mixer's handle must not reach the new one",
                    RxEngineNative.rxMixerPlayLocalTone(old, RxEngineNative.RX_LOCAL_TONE_START));
            Assert.assertTrue(RxEngineNative.rxMixerPlayLocalTone(fresh, RxEngineNative.RX_LOCAL_TONE_START));
            // A stale destroy frees nothing: the new mixer keeps working.
            RxEngineNative.rxMixerDestroy(old);
            Assert.assertTrue(RxEngineNative.rxMixerPlayLocalTone(fresh, RxEngineNative.RX_LOCAL_TONE_START));
        } finally {
            RxEngineNative.rxMixerDestroy(fresh);
        }
    }

    @Test
    public void floorIdleEndsOnlyAPlayingSession() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long mixer = RxEngineNative.rxMixerCreate(960);
        try {
            Assert.assertNotEquals(0L, mixer);
            Assert.assertFalse("no spurt of session 5 is playing",
                    RxEngineNative.rxMixerEndSessionOnIdle(mixer, 5));
            Assert.assertFalse("a 0 handle is ignored", RxEngineNative.rxMixerEndSessionOnIdle(0L, 5));
        } finally {
            RxEngineNative.rxMixerDestroy(mixer);
        }
        Assert.assertFalse("a destroyed mixer's handle is ignored",
                RxEngineNative.rxMixerEndSessionOnIdle(mixer, 5));
    }
}
