package se.lublin.humla.test;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.encoder.OpusEncoder;
import se.lublin.humla.audio.encoder.PreprocessingEncoder;
import se.lublin.humla.audio.encoder.ResamplingEncoder;
import se.lublin.humla.net.PacketBuffer;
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
    public void opusEncodeDecodePipelineMatchesContract() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        int frameSize = AudioHandler.FRAME_SIZE; // 480 samples (10ms at 48kHz)
        int framesPerPacket = 2; // 20ms packet
        OpusEncoder encoder = new OpusEncoder(AudioHandler.SAMPLE_RATE, 1, frameSize, framesPerPacket, 32000, 1024);
        NativeAudio.OpusDecoder decoder = new NativeAudio.OpusDecoder(AudioHandler.SAMPLE_RATE, 1);

        try {
            Assert.assertEquals(32000, encoder.getBitrate());

            short[] frameA = synthSine(frameSize, AudioHandler.SAMPLE_RATE, 440.0, 12000.0);
            short[] frameB = synthSine(frameSize, AudioHandler.SAMPLE_RATE, 440.0, 12000.0);

            int encodedLen = 0;
            for (int iter = 0; iter < 3; iter++) {
                Assert.assertEquals(0, encoder.encode(frameA, frameSize));
                Assert.assertFalse(encoder.isReady());
                encodedLen = encoder.encode(frameB, frameSize);
                Assert.assertTrue(encodedLen > 2);
                Assert.assertTrue(encoder.isReady());
                if (iter < 2) {
                    PacketBuffer discard = PacketBuffer.allocate(1024);
                    encoder.getEncodedData(discard);
                }
            }

            PacketBuffer pb = PacketBuffer.allocate(1024);
            encoder.getEncodedData(pb);
            Assert.assertFalse(encoder.isReady());

            byte[] packetBytes = new byte[pb.size()];
            pb.rewind();
            pb.readBytes(packetBytes, 0, packetBytes.length);

            PacketBuffer reader = new PacketBuffer(packetBytes, packetBytes.length);
            long header = reader.readLong();
            int size = (int) (header & ((1 << 13) - 1));
            boolean terminated = (header & (1L << 13)) != 0;
            Assert.assertEquals(encodedLen, size);
            Assert.assertFalse(terminated);

            byte[] payload = new byte[size];
            reader.readBytes(payload, 0, size);
            Assert.assertEquals(1, NativeAudio.opusPacketGetNbFrames(payload, size));
            Assert.assertEquals(frameSize * framesPerPacket,
                    NativeAudio.opusPacketGetSamplesPerFrame(payload, AudioHandler.SAMPLE_RATE));

            float[] floatOut = new float[frameSize * 12];
            int decodedFloat = decoder.decodeFloat(ByteBuffer.wrap(payload), size, floatOut, floatOut.length);
            Assert.assertEquals(frameSize * framesPerPacket, decodedFloat);

            double energy = 0.0;
            for (int i = 0; i < decodedFloat; i++) {
                energy += floatOut[i] * floatOut[i];
            }
            Assert.assertTrue("Expected audible energy after Opus decode", energy > 0.1);

            short[] shortOut = new short[frameSize * framesPerPacket];
            int decodedShort = decoder.decodeShort(ByteBuffer.wrap(payload), size, shortOut, shortOut.length);
            Assert.assertEquals(frameSize * framesPerPacket, decodedShort);

            // PLC on null packet + direct ByteBuffer decode path
            Assert.assertEquals(frameSize, decoder.decodeFloat(null, 0, floatOut, frameSize));
            ByteBuffer direct = ByteBuffer.allocateDirect(size);
            direct.put(payload);
            direct.flip();
            Assert.assertEquals(frameSize * framesPerPacket,
                    decoder.decodeFloat(direct, size, floatOut, floatOut.length));

            // Terminator tail packet
            encoder.terminate();
            Assert.assertTrue(encoder.isReady());
            PacketBuffer tailBuf = PacketBuffer.allocate(1024);
            encoder.getEncodedData(tailBuf);
            tailBuf.rewind();
            long tailHeader = tailBuf.readLong();
            Assert.assertTrue((tailHeader & (1L << 13)) != 0);
        } finally {
            decoder.destroy();
            decoder.destroy();
            encoder.destroy();
            encoder.destroy();
        }
    }

    @Test
    public void speexJitterBufferPreservesOrderAndUserData() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long jb = NativeAudio.jitterBufferCreate(AudioHandler.FRAME_SIZE);
        Assert.assertNotEquals(0L, jb);
        try {
            Assert.assertEquals(0, NativeAudio.jitterBufferCtlSetInt(
                    jb, NativeAudio.JITTER_BUFFER_SET_MARGIN, 7 * AudioHandler.FRAME_SIZE));

            byte[] p0 = new byte[]{10, 20, 30};
            byte[] p1 = new byte[]{11, 21, 31, 41};
            byte[] p2 = new byte[]{12, 22};

            NativeAudio.jitterBufferPut(jb, p0, 0, p0.length, 0, 480, 0, 0);
            NativeAudio.jitterBufferPut(jb, p2, 0, p2.length, 960, 480, 2, 1);
            NativeAudio.jitterBufferPut(jb, p1, 0, p1.length, 480, 480, 1, 2);

            Assert.assertEquals(3, NativeAudio.jitterBufferCtlGetInt(
                    jb, NativeAudio.JITTER_BUFFER_GET_AVAILABLE_COUNT));

            byte[] out = new byte[4096];
            int[] meta = new int[2];

            Assert.assertEquals(NativeAudio.JITTER_BUFFER_OK,
                    NativeAudio.jitterBufferGet(jb, out, out.length, 480, meta));
            Assert.assertEquals(p0.length, meta[0]);
            Assert.assertEquals(0, meta[1]);
            NativeAudio.jitterBufferTick(jb);

            Assert.assertEquals(NativeAudio.JITTER_BUFFER_OK,
                    NativeAudio.jitterBufferGet(jb, out, out.length, 480, meta));
            Assert.assertEquals(p1.length, meta[0]);
            Assert.assertEquals(2, meta[1]);
            NativeAudio.jitterBufferTick(jb);

            Assert.assertEquals(NativeAudio.JITTER_BUFFER_OK,
                    NativeAudio.jitterBufferGet(jb, out, out.length, 480, meta));
            Assert.assertEquals(p2.length, meta[0]);
            Assert.assertEquals(1, meta[1]);
            NativeAudio.jitterBufferTick(jb);

            Assert.assertEquals(1440, NativeAudio.jitterBufferGetPointerTimestamp(jb));
            NativeAudio.jitterBufferUpdateDelay(jb);
            Assert.assertNotEquals(NativeAudio.JITTER_BUFFER_OK,
                    NativeAudio.jitterBufferGet(jb, out, out.length, 480, meta));

            NativeAudio.jitterBufferReset(jb);
            Assert.assertEquals(0, NativeAudio.jitterBufferCtlGetInt(
                    jb, NativeAudio.JITTER_BUFFER_GET_AVAILABLE_COUNT));
        } finally {
            NativeAudio.jitterBufferDestroy(jb);
            NativeAudio.jitterBufferDestroy(jb);
        }
    }

    @Test
    public void preprocessingAndResamplingEncodersProduceValidOpus() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        int frameSize = AudioHandler.FRAME_SIZE;
        OpusEncoder baseOpus1 = new OpusEncoder(AudioHandler.SAMPLE_RATE, 1, frameSize, 1, 32000, 1024);
        PreprocessingEncoder pp = new PreprocessingEncoder(baseOpus1, frameSize, AudioHandler.SAMPLE_RATE);
        try {
            for (int i = 0; i < 4; i++) {
                short[] frame = synthSine(frameSize, AudioHandler.SAMPLE_RATE, 500.0, 8000.0);
                int len = pp.encode(frame, frameSize);
                Assert.assertTrue(len > 2);
                Assert.assertTrue(pp.isReady());
                PacketBuffer pb = PacketBuffer.allocate(1024);
                pp.getEncodedData(pb);
            }
        } finally {
            pp.destroy();
        }

        OpusEncoder baseOpus2 = new OpusEncoder(AudioHandler.SAMPLE_RATE, 1, frameSize, 1, 32000, 1024);
        ResamplingEncoder rs = new ResamplingEncoder(baseOpus2, 1, 16000, frameSize, AudioHandler.SAMPLE_RATE);
        try {
            short[] frame16k = synthSine(160, 16000.0, 440.0, 10000.0);
            int len = rs.encode(frame16k, 160);
            Assert.assertTrue(len > 2);
            PacketBuffer pb = PacketBuffer.allocate(1024);
            rs.getEncodedData(pb);
        } finally {
            rs.destroy();
        }
    }

    @Test
    public void speexDecoderPlcSupportsFloatAndShort() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        NativeAudio.SpeexDecoder dec = new NativeAudio.SpeexDecoder();
        try {
            float[] outF = new float[640];
            short[] outS = new short[640];
            Assert.assertEquals(640, dec.decodeFloat(null, 0, outF, 640));
            Assert.assertEquals(640, dec.decodeShort(null, 0, outS, 640));
        } finally {
            dec.destroy();
            dec.destroy();
        }
    }

    @Test
    public void rnnoiseAttenuatesNoiseViaJni() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long handle = NativeAudio.rnnoiseCreate();
        Assert.assertTrue(handle != 0L);
        try {
            int state = 0x12345678;
            double initialRms = 0.0;
            double finalRms = 0.0;
            for (int f = 0; f < 50; f++) {
                short[] pcm = new short[AudioHandler.FRAME_SIZE];
                double sumSq = 0.0;
                for (int i = 0; i < pcm.length; i++) {
                    state = state * 1664525 + 1013904223;
                    short s = (short) (((short) (state >>> 16)) / 22);
                    pcm[i] = s;
                    sumSq += (double) s * s;
                }
                if (f == 0) {
                    initialRms = Math.sqrt(sumSq / pcm.length);
                }
                float vad = NativeAudio.rnnoiseProcess(handle, pcm, pcm.length);
                Assert.assertTrue("Expected valid VAD probability", vad >= 0.0f && vad <= 1.0f);
                double outSq = 0.0;
                for (short s : pcm) {
                    outSq += (double) s * s;
                }
                finalRms = Math.sqrt(outSq / pcm.length);
            }
            Assert.assertTrue(
                    "Expected RNNoise to attenuate noise: initial=" + initialRms + " final=" + finalRms,
                    finalRms < initialRms * 0.6);
        } finally {
            NativeAudio.rnnoiseDestroy(handle);
            NativeAudio.rnnoiseDestroy(handle);
        }
    }

    @Test
    public void fusedTxPipelineMixerAndUdpHeaderParseWorkViaJni() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        OpusEncoder fused = new OpusEncoder(
                AudioHandler.SAMPLE_RATE, 1, AudioHandler.FRAME_SIZE, 2, 32000, 1024, true);
        try {
            short[] frame = synthSine(AudioHandler.FRAME_SIZE, AudioHandler.SAMPLE_RATE, 440.0, 8000.0);
            Assert.assertEquals(0, fused.encode(frame, AudioHandler.FRAME_SIZE));
            int encoded = fused.encode(frame, AudioHandler.FRAME_SIZE);
            Assert.assertTrue(encoded > 2);
            Assert.assertTrue(fused.isReady());
            PacketBuffer pb = PacketBuffer.allocate(1024);
            fused.getEncodedData(pb);
            Assert.assertEquals(32000, fused.getBitrate());
        } finally {
            fused.destroy();
        }

        byte[] udpPkt = new byte[]{0x20, 0x2A, (byte) 0x81, 0x2C, 0x11, 0x22};
        long[] meta = new long[3];
        Assert.assertTrue(NativeAudio.parseUdpVoiceHeader(udpPkt, udpPkt.length, meta));
        Assert.assertEquals(42L, meta[0]);
        Assert.assertEquals(300L, meta[1]);
        Assert.assertEquals(4L, meta[2]);

        float[][] sources = new float[][]{
                new float[]{0.5f, -0.5f, 0.8f, -0.9f},
                new float[]{0.25f, 0.25f, 0.8f, -0.9f}
        };
        short[] mixed = new short[4];
        NativeAudio.mixFloatToShort(sources, 2, mixed, 0, 4);
        Assert.assertTrue(Math.abs(mixed[0] - (int) (0.75f * Short.MAX_VALUE)) <= 1);
        Assert.assertEquals(Short.MAX_VALUE, mixed[2]);
        Assert.assertEquals(-Short.MAX_VALUE, mixed[3]);
    }

    @Test
    public void rxMixerDecodesPacketAndEmitsTalkEventsViaJni() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        long rxHandle = NativeAudio.rxMixerCreate(AudioHandler.FRAME_SIZE * 2);
        Assert.assertTrue(rxHandle != 0L);
        try {
            OpusEncoder fused = new OpusEncoder(
                    AudioHandler.SAMPLE_RATE, 1, AudioHandler.FRAME_SIZE, 2, 32000, 1024, true);
            try {
                short[] frame = synthSine(AudioHandler.FRAME_SIZE, AudioHandler.SAMPLE_RATE, 440.0, 8000.0);
                Assert.assertEquals(0, fused.encode(frame, AudioHandler.FRAME_SIZE));
                Assert.assertTrue(fused.encode(frame, AudioHandler.FRAME_SIZE) > 2);
                PacketBuffer pb = PacketBuffer.allocate(1024);
                fused.getEncodedData(pb);
                byte[] payload = new byte[pb.size()];
                pb.rewind();
                pb.readBytes(payload, 0, payload.length);

                NativeAudio.rxMixerPushPacket(rxHandle, 9, 0, 0, payload, 0, payload.length);
                short[] outPcm = new short[AudioHandler.FRAME_SIZE * 2];
                int[] events = new int[32];
                long[] stats = new long[2];
                int eventCount = NativeAudio.rxMixerMixFrame(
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
            NativeAudio.rxMixerDestroy(rxHandle);
        }
    }

    private static byte[] ivStartingWith(int first) {
        byte[] iv = new byte[16];
        iv[0] = (byte) first;
        return iv;
    }

    @Test
    public void udpEngineKeepsEncryptIvAcrossDecryptIvUpdate() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        DatagramSocket receiver = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        long h = 0L;
        try {
            h = NativeAudio.udpEngineConnect("127.0.0.1", receiver.getLocalPort(), 0L);
            Assert.assertTrue(h != 0L);
            byte[] key = new byte[16];
            Arrays.fill(key, (byte) 7);
            byte[] eiv = ivStartingWith(0x10);
            byte[] div = ivStartingWith(0x20);
            byte[] div2 = ivStartingWith(0x80);
            div2[1] = 0x05;
            Assert.assertTrue(NativeAudio.udpEngineSetCryptKeys(h, key, eiv, div));
            for (int i = 0; i < 3; i++) {
                Assert.assertTrue(NativeAudio.udpEngineSend(h, new byte[]{(byte) 0x80, 1, 2, 3}, 4));
            }
            byte[] out = new byte[16];
            Assert.assertTrue(NativeAudio.udpEngineGetEncryptIv(h, out));
            Assert.assertEquals(0x13, out[0] & 0xff);
            Assert.assertTrue(NativeAudio.udpEngineSetDecryptIv(h, div2));
            Assert.assertTrue(NativeAudio.udpEngineGetEncryptIv(h, out));
            Assert.assertEquals(0x13, out[0] & 0xff);
        } finally {
            NativeAudio.udpEngineDisconnect(h);
            receiver.close();
        }
    }

    @Test
    public void udpEngineGetEncryptIvFailsBeforeKeys() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        DatagramSocket receiver = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        long h = 0L;
        try {
            h = NativeAudio.udpEngineConnect("127.0.0.1", receiver.getLocalPort(), 0L);
            Assert.assertTrue(h != 0L);
            Assert.assertFalse(NativeAudio.udpEngineGetEncryptIv(h, new byte[16]));
            Assert.assertFalse(NativeAudio.udpEngineSetDecryptIv(h, new byte[16]));
            Assert.assertFalse(NativeAudio.udpEngineGetEncryptIv(h, new byte[15]));
        } finally {
            NativeAudio.udpEngineDisconnect(h);
            receiver.close();
        }
    }
}
