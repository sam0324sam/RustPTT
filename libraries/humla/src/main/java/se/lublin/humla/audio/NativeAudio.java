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
    public static final int OPUS_GET_BITRATE_REQUEST = 4003;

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

    public static long opusDecoderCreate(int sampleRate, int channels, int[] outError)
            throws NativeAudioException {
        ensureLoaded();
        return nativeOpusDecoderCreate(sampleRate, channels, outError);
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

    private static native long nativeOpusDecoderCreate(int sampleRate, int channels, int[] outError);
    private static native int nativeOpusDecodeShort(long handle, byte[] data, int offset, int len,
                                                    short[] outPcm, int frameSize, int decodeFec);
    private static native void nativeOpusDecoderDestroy(long handle);
    private static native long nativeSpeexResamplerCreate(int channels, int inRate, int outRate, int quality);
    private static native int nativeSpeexResamplerProcessInt(long handle, int channelIndex,
                                                             short[] inPcm, int inLen,
                                                             short[] outPcm, int outLen);
    private static native void nativeSpeexResamplerDestroy(long handle);

    private static native long nativeTxPipelineCreate(int sampleRate, int channels, int frameSize,
                                                      int framesPerPacket, int bitrate, boolean enableRnnoise);
    private static native int nativeTxPipelineEncode(long handle, short[] pcm, int frameSize,
                                                     byte[] outData, int maxDataBytes);
    private static native int nativeTxPipelineFlush(long handle, byte[] outData, int maxDataBytes);
    private static native int nativeTxPipelineCtlGetInt(long handle, int request);
    private static native void nativeTxPipelineDestroy(long handle);

    private static native boolean nativeParseUdpVoiceHeader(byte[] data, int len, long[] outMeta);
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
