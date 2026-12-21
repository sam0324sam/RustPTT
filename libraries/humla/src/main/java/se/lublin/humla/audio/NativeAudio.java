/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.audio;

import java.nio.ByteBuffer;

import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.OcbAes128Native;

/**
 * Direct JNI bridge to the Opus, Speex, and JitterBuffer modules bundled into {@code libmumla_native.so}.
 * Replaces the legacy {@code javacpp:0.7} wrapper and standalone {@code libjniopus.so}/{@code libjnispeex.so}.
 */
public final class NativeAudio {
    public static final int OPUS_OK = 0;
    public static final int OPUS_BAD_ARG = -1;
    public static final int OPUS_APPLICATION_VOIP = 2048;

    public static final int OPUS_SET_BITRATE_REQUEST = 4002;
    public static final int OPUS_GET_BITRATE_REQUEST = 4003;
    public static final int OPUS_SET_VBR_REQUEST = 4006;
    public static final int OPUS_SET_COMPLEXITY_REQUEST = 4010;
    public static final int OPUS_SET_INBAND_FEC_REQUEST = 4012;
    public static final int OPUS_SET_PACKET_LOSS_PERC_REQUEST = 4014;
    public static final int OPUS_SET_SIGNAL_REQUEST = 4024;
    public static final int OPUS_SIGNAL_VOICE = 3001;

    public static final int JITTER_BUFFER_OK = 0;
    public static final int JITTER_BUFFER_MISSING = 1;
    public static final int JITTER_BUFFER_INSERTION = 2;
    public static final int JITTER_BUFFER_INTERNAL_ERROR = -1;
    public static final int JITTER_BUFFER_BAD_ARGUMENT = -2;

    public static final int JITTER_BUFFER_SET_MARGIN = 0;
    public static final int JITTER_BUFFER_GET_MARGIN = 1;
    public static final int JITTER_BUFFER_GET_AVAILABLE_COUNT = 3;

    public static final int SPEEX_PREPROCESS_SET_DENOISE = 0;
    public static final int SPEEX_PREPROCESS_SET_AGC = 2;
    public static final int SPEEX_PREPROCESS_SET_VAD = 4;
    public static final int SPEEX_PREPROCESS_SET_DEREVERB = 8;
    public static final int SPEEX_PREPROCESS_SET_PROB_START = 14;
    public static final int SPEEX_PREPROCESS_SET_NOISE_SUPPRESS = 18;
    public static final int SPEEX_PREPROCESS_SET_AGC_TARGET = 46;

    public static final int RESAMPLER_ERR_SUCCESS = 0;

    private NativeAudio() {
    }

    public static boolean isAvailable() {
        return OcbAes128Native.isAvailable();
    }

    private static void ensureLoaded() throws NativeAudioException {
        if (!isAvailable()) {
            throw new NativeAudioException("libmumla_native.so is not loaded");
        }
    }

    public static long opusEncoderCreate(int sampleRate, int channels, int application, int[] outError)
            throws NativeAudioException {
        ensureLoaded();
        return nativeOpusEncoderCreate(sampleRate, channels, application, outError);
    }

    public static int opusEncoderCtlSetInt(long handle, int request, int value) {
        if (!isAvailable() || handle == 0L) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusEncoderCtlSetInt(handle, request, value);
    }

    public static int opusEncoderCtlGetInt(long handle, int request) {
        if (!isAvailable() || handle == 0L) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusEncoderCtlGetInt(handle, request);
    }

    public static int opusEncode(long handle, short[] pcm, int frameSize, byte[] outData, int maxDataBytes) {
        if (!isAvailable() || handle == 0L || pcm == null || outData == null) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusEncode(handle, pcm, frameSize, outData, maxDataBytes);
    }

    public static void opusEncoderDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeOpusEncoderDestroy(handle);
        }
    }

    public static long opusDecoderCreate(int sampleRate, int channels, int[] outError)
            throws NativeAudioException {
        ensureLoaded();
        return nativeOpusDecoderCreate(sampleRate, channels, outError);
    }

    public static int opusDecodeFloat(long handle, byte[] data, int offset, int len,
                                      float[] outPcm, int frameSize, int decodeFec) {
        if (!isAvailable() || handle == 0L || outPcm == null) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusDecodeFloat(handle, data, offset, len, outPcm, frameSize, decodeFec);
    }

    public static int opusDecodeShort(long handle, byte[] data, int offset, int len,
                                      short[] outPcm, int frameSize, int decodeFec) {
        if (!isAvailable() || handle == 0L || outPcm == null) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusDecodeShort(handle, data, offset, len, outPcm, frameSize, decodeFec);
    }

    public static void opusDecoderDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeOpusDecoderDestroy(handle);
        }
    }

    public static int opusPacketGetNbFrames(byte[] data, int len) {
        if (!isAvailable() || data == null || len <= 0) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusPacketGetNbFrames(data, len);
    }

    public static int opusPacketGetSamplesPerFrame(byte[] data, int sampleRate) {
        if (!isAvailable() || data == null || data.length == 0) {
            return OPUS_BAD_ARG;
        }
        return nativeOpusPacketGetSamplesPerFrame(data, sampleRate);
    }

    public static long jitterBufferCreate(int frameSize) throws NativeAudioException {
        ensureLoaded();
        return nativeJitterBufferCreate(frameSize);
    }

    public static int jitterBufferCtlSetInt(long handle, int request, int value) {
        if (!isAvailable() || handle == 0L) {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }
        return nativeJitterBufferCtlSetInt(handle, request, value);
    }

    public static int jitterBufferCtlGetInt(long handle, int request) {
        if (!isAvailable() || handle == 0L) {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }
        return nativeJitterBufferCtlGetInt(handle, request);
    }

    public static int jitterBufferGetPointerTimestamp(long handle) {
        if (!isAvailable() || handle == 0L) {
            return 0;
        }
        return nativeJitterBufferGetPointerTimestamp(handle);
    }

    public static void jitterBufferPut(long handle, byte[] data, int offset, int len,
                                       int timestamp, int span, int sequence, int userData) {
        if (!isAvailable() || handle == 0L || data == null || len <= 0) {
            return;
        }
        nativeJitterBufferPut(handle, data, offset, len, timestamp, span, sequence, userData);
    }

    public static int jitterBufferGet(long handle, byte[] outData, int maxLen, int frameSize, int[] outMeta) {
        if (!isAvailable() || handle == 0L || outData == null) {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }
        return nativeJitterBufferGet(handle, outData, maxLen, frameSize, outMeta);
    }

    public static int jitterBufferUpdateDelay(long handle) {
        if (!isAvailable() || handle == 0L) {
            return JITTER_BUFFER_BAD_ARGUMENT;
        }
        return nativeJitterBufferUpdateDelay(handle);
    }

    public static void jitterBufferTick(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeJitterBufferTick(handle);
        }
    }

    public static void jitterBufferReset(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeJitterBufferReset(handle);
        }
    }

    public static void jitterBufferDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeJitterBufferDestroy(handle);
        }
    }

    public static long speexPreprocessCreate(int frameSize, int sampleRate) {
        if (!isAvailable()) {
            return 0L;
        }
        return nativeSpeexPreprocessCreate(frameSize, sampleRate);
    }

    public static int speexPreprocessCtlSetInt(long handle, int request, int value) {
        if (!isAvailable() || handle == 0L) {
            return -1;
        }
        return nativeSpeexPreprocessCtlSetInt(handle, request, value);
    }

    public static int speexPreprocessRun(long handle, short[] pcm, int frameSize) {
        if (!isAvailable() || handle == 0L || pcm == null) {
            return -1;
        }
        return nativeSpeexPreprocessRun(handle, pcm, frameSize);
    }

    public static void speexPreprocessDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeSpeexPreprocessDestroy(handle);
        }
    }

    public static long speexResamplerCreate(int channels, int inRate, int outRate, int quality) {
        if (!isAvailable()) {
            return 0L;
        }
        return nativeSpeexResamplerCreate(channels, inRate, outRate, quality);
    }

    public static int speexResamplerProcessInt(long handle, int channelIndex, short[] inPcm, int inLen,
                                               short[] outPcm, int outLen) {
        if (!isAvailable() || handle == 0L || inPcm == null || outPcm == null) {
            return -1;
        }
        return nativeSpeexResamplerProcessInt(handle, channelIndex, inPcm, inLen, outPcm, outLen);
    }

    public static void speexResamplerDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeSpeexResamplerDestroy(handle);
        }
    }

    public static long speexDecoderCreate() throws NativeAudioException {
        ensureLoaded();
        return nativeSpeexDecoderCreate();
    }

    public static int speexDecodeFloat(long handle, byte[] data, int offset, int len,
                                       float[] outPcm, int frameSize) {
        if (!isAvailable() || handle == 0L || outPcm == null) {
            return -1;
        }
        return nativeSpeexDecodeFloat(handle, data, offset, len, outPcm, frameSize);
    }

    public static int speexDecodeShort(long handle, byte[] data, int offset, int len,
                                       short[] outPcm, int frameSize) {
        if (!isAvailable() || handle == 0L || outPcm == null) {
            return -1;
        }
        return nativeSpeexDecodeShort(handle, data, offset, len, outPcm, frameSize);
    }

    public static void speexDecoderDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeSpeexDecoderDestroy(handle);
        }
    }

    public static long rnnoiseCreate() throws NativeAudioException {
        ensureLoaded();
        return nativeRnnoiseCreate();
    }

    public static float rnnoiseProcess(long handle, short[] pcm, int len) {
        if (!isAvailable() || handle == 0L || pcm == null || len <= 0) {
            return -1.0f;
        }
        return nativeRnnoiseProcess(handle, pcm, len);
    }

    public static void rnnoiseDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeRnnoiseDestroy(handle);
        }
    }

    public static long txPipelineCreate(int sampleRate, int channels, int frameSize,
                                        int framesPerPacket, int bitrate, boolean enableRnnoise)
            throws NativeAudioException {
        ensureLoaded();
        return nativeTxPipelineCreate(sampleRate, channels, frameSize, framesPerPacket, bitrate, enableRnnoise);
    }

    public static int txPipelineEncode(long handle, short[] pcm, int frameSize, byte[] outData, int maxDataBytes) {
        if (!isAvailable() || handle == 0L || pcm == null || outData == null) {
            return OPUS_BAD_ARG;
        }
        return nativeTxPipelineEncode(handle, pcm, frameSize, outData, maxDataBytes);
    }

    public static int txPipelineFlush(long handle, byte[] outData, int maxDataBytes) {
        if (!isAvailable() || handle == 0L || outData == null) {
            return OPUS_BAD_ARG;
        }
        return nativeTxPipelineFlush(handle, outData, maxDataBytes);
    }

    public static int txPipelineCtlGetInt(long handle, int request) {
        if (!isAvailable() || handle == 0L) {
            return OPUS_BAD_ARG;
        }
        return nativeTxPipelineCtlGetInt(handle, request);
    }

    public static void txPipelineDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeTxPipelineDestroy(handle);
        }
    }

    public static boolean parseUdpVoiceHeader(byte[] data, int len, long[] outMeta) {
        if (!isAvailable() || data == null || outMeta == null || outMeta.length < 3 || len < 3) {
            return false;
        }
        return nativeParseUdpVoiceHeader(data, len, outMeta);
    }

    public static void mixFloatToShort(float[][] sources, int sourceCount, short[] outPcm, int offset, int len) {
        if (isAvailable() && sources != null && sourceCount > 0 && outPcm != null && len > 0) {
            nativeMixFloatToShort(sources, sourceCount, outPcm, offset, len);
        }
    }

    public static long rxMixerCreate(int requestedSamples) throws NativeAudioException {
        ensureLoaded();
        return nativeRxMixerCreate(requestedSamples);
    }

    public static void rxMixerPushPacket(long handle, int session, int flags, int seq,
                                         byte[] payload, int offset, int len) {
        if (isAvailable() && handle != 0L && payload != null && len > 0) {
            nativeRxMixerPushPacket(handle, session, flags, seq, payload, offset, len);
        }
    }

    public static boolean rxMixerPushRawVoicePacket(long handle, byte[] rawVoice, int len) {
        return isAvailable() && handle != 0L && rawVoice != null && len >= 3
                && nativeRxMixerPushRawVoicePacket(handle, rawVoice, len);
    }

    public static int rxMixerMixFrame(long handle, short[] outPcm, int requestedSamples,
                                      int[] outTalkEvents, long[] outStats) {
        if (!isAvailable() || handle == 0L || outPcm == null) {
            return -1;
        }
        return nativeRxMixerMixFrame(handle, outPcm, requestedSamples, outTalkEvents, outStats);
    }

    public static boolean rxMixerWaitForAudio(long handle, long timeoutMs) {
        return isAvailable() && handle != 0L && nativeRxMixerWaitForAudio(handle, timeoutMs);
    }

    public static void rxMixerNotifyAudio(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeRxMixerNotifyAudio(handle);
        }
    }

    public static final int RX_LOCAL_TONE_STOP = 0;
    public static final int RX_LOCAL_TONE_START = 1;
    public static final int RX_LOCAL_TONE_END = 2;
    public static final int RX_LOCAL_TONE_BUSY = 3;
    public static final int RX_LOCAL_TONE_LOCK = 4;
    public static final int RX_LOCAL_TONE_UNLOCK_ACK = 5;
    public static final int RX_LOCAL_TONE_TOT_WARNING = 6;
    public static final int RX_LOCAL_TONE_SERVER_DOWN = 7;
    /**
     * Talk-event state (not a talk state) from {@link #rxMixerMixFrame}: the event's session
     * slot holds the offset in the chunk just mixed where the local permit tone ended.
     * Mirrors {@code rx_mixer::TALK_EVENT_PERMIT_TONE_END}.
     */
    public static final int TALK_EVENT_PERMIT_TONE_END = 0xFE;
    /**
     * Length of the local permit tone; mirrors {@code TONE_PERMIT_LOW_MS + TONE_PERMIT_HIGH_MS}
     * in {@code rx_mixer.rs}.
     */
    public static final long PERMIT_TONE_DURATION_MS = 50L;

    public static final int LED_OFF = 0;
    public static final int LED_IDLE_CONNECTED = 1;
    public static final int LED_DISCONNECTED = 2;
    public static final int LED_TX_TALKING = 3;
    public static final int LED_RX_RECEIVING = 4;
    public static final int LED_LOW_BATTERY_IDLE = 5;
    public static final int LED_BUSY_ERROR = 6;

    public static boolean setHardwareLedState(int state, boolean force) {
        return isAvailable() && nativeLedSetState(state, force);
    }

    public static void rxMixerSetTonesEnabled(long handle, boolean enabled) {
        if (isAvailable() && handle != 0L) {
            nativeRxMixerSetTonesEnabled(handle, enabled);
        }
    }

    public static boolean rxMixerPlayLocalTone(long handle, int toneType) {
        return isAvailable() && handle != 0L && nativeRxMixerPlayLocalTone(handle, toneType);
    }

    public static int rxMixerPlayMop1(long handle, byte[] packedClips, float gain) {
        if (!isAvailable() || handle == 0L || packedClips == null || packedClips.length == 0) {
            return 0;
        }
        return nativeRxMixerPlayMop1(handle, packedClips, gain);
    }

    public static void rxMixerClear(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeRxMixerClear(handle);
        }
    }

    public static void rxMixerDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeRxMixerDestroy(handle);
        }
    }

    public static long udpEngineConnect(String host, int port, long rxMixerHandle) {
        if (!isAvailable() || host == null) {
            return 0L;
        }
        return nativeUdpEngineConnect(host, port, rxMixerHandle);
    }

    public static boolean udpEngineSetCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv) {
        return isAvailable() && handle != 0L && key != null && encIv != null && decIv != null
                && nativeUdpEngineSetCryptKeys(handle, key, encIv, decIv);
    }

    /** Replaces only the decrypt IV; the encrypt IV and cipher stay as they are. */
    public static boolean udpEngineSetDecryptIv(long handle, byte[] decIv) {
        return isAvailable() && handle != 0L && decIv != null && decIv.length >= 16
                && nativeUdpEngineSetDecryptIv(handle, decIv);
    }

    /** Copies the current encrypt IV into the first 16 bytes of {@code outEncIv}. */
    public static boolean udpEngineGetEncryptIv(long handle, byte[] outEncIv) {
        return isAvailable() && handle != 0L && outEncIv != null && outEncIv.length >= 16
                && nativeUdpEngineGetEncryptIv(handle, outEncIv);
    }

    public static void udpEngineSetRxMixer(long handle, long rxMixerHandle) {
        if (isAvailable() && handle != 0L) {
            nativeUdpEngineSetRxMixer(handle, rxMixerHandle);
        }
    }

    public static void udpEngineSetMutedSessions(long handle, int[] sessions, int count) {
        if (isAvailable() && handle != 0L) {
            nativeUdpEngineSetMutedSessions(handle, sessions, count);
        }
    }

    public static boolean udpEngineSend(long handle, byte[] plainData, int len) {
        return isAvailable() && handle != 0L && plainData != null && len > 0
                && nativeUdpEngineSend(handle, plainData, len);
    }

    public static int udpEnginePollEvent(long handle, byte[] outPingBytes, long timeoutMs) {
        if (!isAvailable() || handle == 0L) {
            return -3;
        }
        return nativeUdpEnginePollEvent(handle, outPingBytes, timeoutMs);
    }

    public static void udpEngineGetStats(long handle, long[] outStats) {
        if (isAvailable() && handle != 0L && outStats != null && outStats.length >= 5) {
            nativeUdpEngineGetStats(handle, outStats);
        }
    }

    public static void udpEngineDisconnect(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeUdpEngineDisconnect(handle);
        }
    }

    public static long aaudioOutputCreate(long rxHandle, int usage) {
        if (!isAvailable() || rxHandle == 0L) {
            return 0L;
        }
        return nativeAaudioOutputCreate(rxHandle, usage);
    }

    public static boolean aaudioOutputStart(long handle) {
        return isAvailable() && handle != 0L && nativeAaudioOutputStart(handle);
    }

    public static void aaudioOutputStop(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeAaudioOutputStop(handle);
        }
    }

    public static int aaudioOutputPollEvents(long handle, long timeoutMs,
                                             int[] outTalkEvents, long[] outStats) {
        if (!isAvailable() || handle == 0L) {
            return Integer.MIN_VALUE;
        }
        return nativeAaudioOutputPollEvents(handle, timeoutMs, outTalkEvents, outStats);
    }

    public static void aaudioOutputDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeAaudioOutputDestroy(handle);
        }
    }

    public static long aaudioInputCreate(int sampleRate, int framesPerPacket, int bitrate,
                                         boolean enableRnnoise, long udpHandle) {
        if (!isAvailable()) {
            return 0L;
        }
        return nativeAaudioInputCreate(sampleRate, framesPerPacket, bitrate, enableRnnoise, udpHandle);
    }

    public static void aaudioInputSetConfig(long handle, boolean transmitting, boolean muted,
                                            int targetId, float amplitudeBoost, long udpHandle) {
        if (isAvailable() && handle != 0L) {
            nativeAaudioInputSetConfig(handle, transmitting, muted, targetId, amplitudeBoost, udpHandle);
        }
    }

    public static boolean aaudioInputStart(long handle) {
        return isAvailable() && handle != 0L && nativeAaudioInputStart(handle);
    }

    public static void aaudioInputStop(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeAaudioInputStop(handle);
        }
    }

    public static int aaudioInputPollFallbackPacket(long handle, byte[] outPacket) {
        if (!isAvailable() || handle == 0L || outPacket == null) {
            return 0;
        }
        return nativeAaudioInputPollFallbackPacket(handle, outPacket);
    }

    public static long aaudioInputGetStats(long handle) {
        if (!isAvailable() || handle == 0L) {
            return -1L;
        }
        return nativeAaudioInputGetStats(handle);
    }

    public static void aaudioInputDestroy(long handle) {
        if (isAvailable() && handle != 0L) {
            nativeAaudioInputDestroy(handle);
        }
    }

    private static byte[] extractDirectBytes(ByteBuffer input, int inputSize, byte[] scratch) {
        byte[] buf = scratch.length >= inputSize ? scratch : new byte[inputSize];
        int savedPos = input.position();
        input.get(buf, 0, inputSize);
        input.position(savedPos);
        return buf;
    }

    public static class OpusDecoder implements IDecoder {
        private long mHandle;
        private byte[] mDirectScratch = new byte[1024];

        public OpusDecoder(int sampleRate, int channels) throws NativeAudioException {
            int[] error = new int[1];
            mHandle = opusDecoderCreate(sampleRate, channels, error);
            if (mHandle == 0L || error[0] < 0) {
                if (mHandle != 0L) {
                    opusDecoderDestroy(mHandle);
                    mHandle = 0L;
                }
                throw new NativeAudioException("Opus decoder initialization failed with error: " + error[0]);
            }
        }

        public int decodeFloat(byte[] data, int offset, int inputSize, float[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Opus decoder already destroyed");
            }
            int result = (data == null || inputSize <= 0)
                    ? opusDecodeFloat(mHandle, null, 0, 0, output, frameSize, 0)
                    : opusDecodeFloat(mHandle, data, offset, inputSize, output, frameSize, 0);
            if (result < 0) {
                throw new NativeAudioException("Opus decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public int decodeFloat(ByteBuffer input, int inputSize, float[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Opus decoder already destroyed");
            }
            int result;
            if (input == null || inputSize <= 0) {
                result = opusDecodeFloat(mHandle, null, 0, 0, output, frameSize, 0);
            } else if (input.hasArray()) {
                result = opusDecodeFloat(
                        mHandle,
                        input.array(),
                        input.arrayOffset() + input.position(),
                        inputSize,
                        output,
                        frameSize,
                        0);
            } else {
                byte[] buf = extractDirectBytes(input, inputSize, mDirectScratch);
                mDirectScratch = buf;
                result = opusDecodeFloat(mHandle, buf, 0, inputSize, output, frameSize, 0);
            }
            if (result < 0) {
                throw new NativeAudioException("Opus decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public int decodeShort(ByteBuffer input, int inputSize, short[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Opus decoder already destroyed");
            }
            int result;
            if (input == null || inputSize <= 0) {
                result = opusDecodeShort(mHandle, null, 0, 0, output, frameSize, 0);
            } else if (input.hasArray()) {
                result = opusDecodeShort(
                        mHandle,
                        input.array(),
                        input.arrayOffset() + input.position(),
                        inputSize,
                        output,
                        frameSize,
                        0);
            } else {
                byte[] buf = extractDirectBytes(input, inputSize, mDirectScratch);
                mDirectScratch = buf;
                result = opusDecodeShort(mHandle, buf, 0, inputSize, output, frameSize, 0);
            }
            if (result < 0) {
                throw new NativeAudioException("Opus decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public void destroy() {
            if (mHandle != 0L) {
                opusDecoderDestroy(mHandle);
                mHandle = 0L;
            }
        }
    }

    public static class SpeexDecoder implements IDecoder {
        private long mHandle;
        private byte[] mDirectScratch = new byte[512];

        public SpeexDecoder() throws NativeAudioException {
            mHandle = speexDecoderCreate();
            if (mHandle == 0L) {
                throw new NativeAudioException("Speex decoder initialization failed");
            }
        }

        public int decodeFloat(byte[] data, int offset, int inputSize, float[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Opus decoder already destroyed");
            }
            int result = (data == null || inputSize <= 0)
                    ? opusDecodeFloat(mHandle, null, 0, 0, output, frameSize, 0)
                    : opusDecodeFloat(mHandle, data, offset, inputSize, output, frameSize, 0);
            if (result < 0) {
                throw new NativeAudioException("Opus decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public int decodeFloat(ByteBuffer input, int inputSize, float[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Speex decoder already destroyed");
            }
            int result;
            if (input == null || inputSize <= 0) {
                result = speexDecodeFloat(mHandle, null, 0, 0, output, frameSize);
            } else if (input.hasArray()) {
                result = speexDecodeFloat(
                        mHandle,
                        input.array(),
                        input.arrayOffset() + input.position(),
                        inputSize,
                        output,
                        frameSize);
            } else {
                byte[] buf = extractDirectBytes(input, inputSize, mDirectScratch);
                mDirectScratch = buf;
                result = speexDecodeFloat(mHandle, buf, 0, inputSize, output, frameSize);
            }
            if (result < 0) {
                throw new NativeAudioException("Speex decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public int decodeShort(ByteBuffer input, int inputSize, short[] output, int frameSize)
                throws NativeAudioException {
            if (mHandle == 0L) {
                throw new NativeAudioException("Speex decoder already destroyed");
            }
            int result;
            if (input == null || inputSize <= 0) {
                result = speexDecodeShort(mHandle, null, 0, 0, output, frameSize);
            } else if (input.hasArray()) {
                result = speexDecodeShort(
                        mHandle,
                        input.array(),
                        input.arrayOffset() + input.position(),
                        inputSize,
                        output,
                        frameSize);
            } else {
                byte[] buf = extractDirectBytes(input, inputSize, mDirectScratch);
                mDirectScratch = buf;
                result = speexDecodeShort(mHandle, buf, 0, inputSize, output, frameSize);
            }
            if (result < 0) {
                throw new NativeAudioException("Speex decoding failed with error: " + result);
            }
            return result;
        }

        @Override
        public void destroy() {
            if (mHandle != 0L) {
                speexDecoderDestroy(mHandle);
                mHandle = 0L;
            }
        }
    }

    private static native long nativeOpusEncoderCreate(int sampleRate, int channels, int application, int[] outError);
    private static native int nativeOpusEncoderCtlSetInt(long handle, int request, int value);
    private static native int nativeOpusEncoderCtlGetInt(long handle, int request);
    private static native int nativeOpusEncode(long handle, short[] pcm, int frameSize, byte[] outData, int maxDataBytes);
    private static native void nativeOpusEncoderDestroy(long handle);

    private static native long nativeOpusDecoderCreate(int sampleRate, int channels, int[] outError);
    private static native int nativeOpusDecodeFloat(long handle, byte[] data, int offset, int len,
                                                    float[] outPcm, int frameSize, int decodeFec);
    private static native int nativeOpusDecodeShort(long handle, byte[] data, int offset, int len,
                                                    short[] outPcm, int frameSize, int decodeFec);
    private static native void nativeOpusDecoderDestroy(long handle);
    private static native int nativeOpusPacketGetNbFrames(byte[] data, int len);
    private static native int nativeOpusPacketGetSamplesPerFrame(byte[] data, int sampleRate);

    private static native long nativeJitterBufferCreate(int frameSize);
    private static native int nativeJitterBufferCtlSetInt(long handle, int request, int value);
    private static native int nativeJitterBufferCtlGetInt(long handle, int request);
    private static native int nativeJitterBufferGetPointerTimestamp(long handle);
    private static native void nativeJitterBufferPut(long handle, byte[] data, int offset, int len,
                                                     int timestamp, int span, int sequence, int userData);
    private static native int nativeJitterBufferGet(long handle, byte[] outData, int maxLen, int frameSize, int[] outMeta);
    private static native int nativeJitterBufferUpdateDelay(long handle);
    private static native void nativeJitterBufferTick(long handle);
    private static native void nativeJitterBufferReset(long handle);
    private static native void nativeJitterBufferDestroy(long handle);

    private static native long nativeSpeexPreprocessCreate(int frameSize, int sampleRate);
    private static native int nativeSpeexPreprocessCtlSetInt(long handle, int request, int value);
    private static native int nativeSpeexPreprocessRun(long handle, short[] pcm, int frameSize);
    private static native void nativeSpeexPreprocessDestroy(long handle);

    private static native long nativeSpeexResamplerCreate(int channels, int inRate, int outRate, int quality);
    private static native int nativeSpeexResamplerProcessInt(long handle, int channelIndex,
                                                             short[] inPcm, int inLen,
                                                             short[] outPcm, int outLen);
    private static native void nativeSpeexResamplerDestroy(long handle);

    private static native long nativeSpeexDecoderCreate();
    private static native int nativeSpeexDecodeFloat(long handle, byte[] data, int offset, int len,
                                                     float[] outPcm, int frameSize);
    private static native int nativeSpeexDecodeShort(long handle, byte[] data, int offset, int len,
                                                     short[] outPcm, int frameSize);
    private static native void nativeSpeexDecoderDestroy(long handle);

    private static native long nativeRnnoiseCreate();
    private static native float nativeRnnoiseProcess(long handle, short[] pcm, int len);
    private static native void nativeRnnoiseDestroy(long handle);

    private static native long nativeTxPipelineCreate(int sampleRate, int channels, int frameSize,
                                                      int framesPerPacket, int bitrate, boolean enableRnnoise);
    private static native int nativeTxPipelineEncode(long handle, short[] pcm, int frameSize,
                                                     byte[] outData, int maxDataBytes);
    private static native int nativeTxPipelineFlush(long handle, byte[] outData, int maxDataBytes);
    private static native int nativeTxPipelineCtlGetInt(long handle, int request);
    private static native void nativeTxPipelineDestroy(long handle);

    private static native boolean nativeParseUdpVoiceHeader(byte[] data, int len, long[] outMeta);
    private static native void nativeMixFloatToShort(float[][] sources, int sourceCount,
                                                     short[] outPcm, int offset, int len);

    private static native long nativeRxMixerCreate(int requestedSamples);
    private static native void nativeRxMixerPushPacket(long handle, int session, int flags, int seq,
                                                       byte[] payload, int offset, int len);
    private static native boolean nativeRxMixerPushRawVoicePacket(long handle, byte[] rawVoice, int len);
    private static native int nativeRxMixerMixFrame(long handle, short[] outPcm, int requestedSamples,
                                                    int[] outTalkEvents, long[] outStats);
    private static native boolean nativeRxMixerWaitForAudio(long handle, long timeoutMs);
    private static native void nativeRxMixerNotifyAudio(long handle);
    private static native void nativeRxMixerSetTonesEnabled(long handle, boolean enabled);
    private static native boolean nativeRxMixerPlayLocalTone(long handle, int toneType);
    private static native int nativeRxMixerPlayMop1(long handle, byte[] packedClips, float gain);
    private static native boolean nativeLedSetState(int state, boolean force);
    private static native void nativeRxMixerClear(long handle);
    private static native void nativeRxMixerDestroy(long handle);

    private static native long nativeUdpEngineConnect(String host, int port, long rxMixerHandle);
    private static native boolean nativeUdpEngineSetCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv);
    private static native boolean nativeUdpEngineSetDecryptIv(long handle, byte[] decIv);
    private static native boolean nativeUdpEngineGetEncryptIv(long handle, byte[] outEncIv);
    private static native void nativeUdpEngineSetRxMixer(long handle, long rxMixerHandle);
    private static native void nativeUdpEngineSetMutedSessions(long handle, int[] sessions, int count);
    private static native boolean nativeUdpEngineSend(long handle, byte[] plainData, int len);
    private static native int nativeUdpEnginePollEvent(long handle, byte[] outPingBytes, long timeoutMs);
    private static native void nativeUdpEngineGetStats(long handle, long[] outStats);
    private static native void nativeUdpEngineDisconnect(long handle);

    private static native long nativeAaudioOutputCreate(long rxHandle, int usage);
    private static native boolean nativeAaudioOutputStart(long handle);
    private static native void nativeAaudioOutputStop(long handle);
    private static native int nativeAaudioOutputPollEvents(long handle, long timeoutMs,
                                                          int[] outTalkEvents, long[] outStats);
    private static native void nativeAaudioOutputDestroy(long handle);

    private static native long nativeAaudioInputCreate(int sampleRate, int framesPerPacket,
                                                      int bitrate, boolean enableRnnoise,
                                                      long udpHandle);
    private static native void nativeAaudioInputSetConfig(long handle, boolean transmitting,
                                                          boolean muted, int targetId,
                                                          float amplitudeBoost, long udpHandle);
    private static native boolean nativeAaudioInputStart(long handle);
    private static native void nativeAaudioInputStop(long handle);
    private static native int nativeAaudioInputPollFallbackPacket(long handle, byte[] outPacket);
    private static native long nativeAaudioInputGetStats(long handle);
    private static native void nativeAaudioInputDestroy(long handle);
}
