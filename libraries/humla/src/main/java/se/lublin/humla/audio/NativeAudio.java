/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.audio;

import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.OcbAes128Native;

/**
 * The JNI binding of {@code libmumla_native.so}: the Rust exports bind to these declarations by
 * name ({@code Java_se_lublin_humla_audio_NativeAudio_native*}), so they stay here. Only the
 * facades call them: {@link CodecNative}, {@link TxEngineNative}, {@link RxEngineNative},
 * {@link HardwareLedNative} and {@link UdpEngineNative}.
 */
public final class NativeAudio {
    private NativeAudio() {
    }

    public static boolean isAvailable() {
        return OcbAes128Native.isAvailable();
    }

    static void ensureLoaded() throws NativeAudioException {
        if (!isAvailable()) {
            throw new NativeAudioException("libmumla_native.so is not loaded");
        }
    }

    static native long nativeOpusDecoderCreate(int sampleRate, int channels, int[] outError);
    static native int nativeOpusDecodeShort(long handle, byte[] data, int offset, int len,
                                                    short[] outPcm, int frameSize, int decodeFec);
    static native void nativeOpusDecoderDestroy(long handle);
    static native long nativeSpeexResamplerCreate(int channels, int inRate, int outRate, int quality);
    static native int nativeSpeexResamplerProcessInt(long handle, int channelIndex,
                                                             short[] inPcm, int inLen,
                                                             short[] outPcm, int outLen);
    static native void nativeSpeexResamplerDestroy(long handle);

    static native long nativeTxPipelineCreate(int sampleRate, int channels, int frameSize,
                                                      int framesPerPacket, int bitrate, boolean enableRnnoise);
    static native int nativeTxPipelineEncode(long handle, short[] pcm, int frameSize,
                                                     byte[] outData, int maxDataBytes);
    static native int nativeTxPipelineFlush(long handle, byte[] outData, int maxDataBytes);
    static native int nativeTxPipelineCtlGetInt(long handle, int request);
    static native void nativeTxPipelineDestroy(long handle);

    static native int nativeBuildOpusVoicePacket(int targetId, long seq, byte[] opus, int opusLen,
                                                 boolean terminator, byte[] outPacket);
    static native boolean nativeParseUdpVoiceHeader(byte[] data, int len, long[] outMeta);
    static native long nativeRxMixerCreate(int requestedSamples);
    static native void nativeRxMixerPushPacket(long handle, int session, int flags, int seq,
                                                       byte[] payload, int offset, int len);
    static native boolean nativeRxMixerPushRawVoicePacket(long handle, byte[] rawVoice, int len);
    static native int nativeRxMixerMixFrame(long handle, short[] outPcm, int requestedSamples,
                                                    int[] outTalkEvents, long[] outStats);
    static native boolean nativeRxMixerWaitForAudio(long handle, long timeoutMs);
    static native void nativeRxMixerNotifyAudio(long handle);
    static native void nativeRxMixerSetTonesEnabled(long handle, boolean enabled);
    static native boolean nativeRxMixerPlayLocalTone(long handle, int toneType);
    static native int nativeRxMixerPlayMop1(long handle, byte[] packedClips, float gain);
    static native boolean nativeLedSetState(int state, boolean force);
    static native boolean nativeRxMixerEndSessionOnIdle(long handle, int session);
    static native void nativeRxMixerClear(long handle);
    static native void nativeRxMixerDestroy(long handle);

    static native long nativeUdpEngineConnect(String host, int port, long rxMixerHandle);
    static native boolean nativeUdpEngineSetCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv);
    static native boolean nativeUdpEngineSetDecryptIv(long handle, byte[] decIv);
    static native boolean nativeUdpEngineGetEncryptIv(long handle, byte[] outEncIv);
    static native void nativeUdpEngineSetRxMixer(long handle, long rxMixerHandle);
    static native boolean nativeUdpEngineSend(long handle, byte[] plainData, int len);
    static native int nativeUdpEnginePollEvent(long handle, byte[] outPingBytes, long timeoutMs);
    static native void nativeUdpEngineGetStats(long handle, long[] outStats);
    static native long nativeUdpEngineLastRxAgeMs(long handle);
    static native void nativeUdpEngineDisconnect(long handle);

    static native long nativeAaudioOutputCreate(long rxHandle, int usage);
    static native boolean nativeAaudioOutputStart(long handle);
    static native void nativeAaudioOutputStop(long handle);
    static native int nativeAaudioOutputPollEvents(long handle, long timeoutMs,
                                                          int[] outTalkEvents, long[] outStats);
    static native void nativeAaudioOutputDestroy(long handle);

    static native long nativeAaudioInputCreate(int sampleRate, int framesPerPacket,
                                                      int bitrate, boolean enableRnnoise,
                                                      long udpHandle);
    static native void nativeAaudioInputSetConfig(long handle, boolean transmitting,
                                                          boolean muted, int targetId,
                                                          float amplitudeBoost, long udpHandle);
    static native boolean nativeAaudioInputStart(long handle);
    static native void nativeAaudioInputStop(long handle);
    static native int nativeAaudioInputPollFallbackPacket(long handle, byte[] outPacket);
    static native long nativeAaudioInputGetStats(long handle);
    static native void nativeAaudioInputDestroy(long handle);
}
