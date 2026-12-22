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

/**
 * The fused native TX pipeline (HPF, wind guard, limiter, Opus) and the AAudio capture engine.
 * The natives themselves stay declared on {@link NativeAudio}, whose JNI names the Rust
 * exports bind to; this facade holds the guarded wrappers its owners call.
 */
public final class TxEngineNative {
    private TxEngineNative() {
    }

    public static long txPipelineCreate(int sampleRate, int channels, int frameSize,
                                        int framesPerPacket, int bitrate, boolean enableRnnoise)
            throws NativeAudioException {
        NativeAudio.ensureLoaded();
        return NativeAudio.nativeTxPipelineCreate(sampleRate, channels, frameSize, framesPerPacket, bitrate, enableRnnoise);
    }

    public static int txPipelineEncode(long handle, short[] pcm, int frameSize, byte[] outData, int maxDataBytes) {
        if (!NativeAudio.isAvailable() || handle == 0L || pcm == null || outData == null) {
            return CodecNative.OPUS_BAD_ARG;
        }
        return NativeAudio.nativeTxPipelineEncode(handle, pcm, frameSize, outData, maxDataBytes);
    }

    public static int txPipelineFlush(long handle, byte[] outData, int maxDataBytes) {
        if (!NativeAudio.isAvailable() || handle == 0L || outData == null) {
            return CodecNative.OPUS_BAD_ARG;
        }
        return NativeAudio.nativeTxPipelineFlush(handle, outData, maxDataBytes);
    }

    /**
     * Writes a complete client UDPVoiceOpus packet (header with the 5-bit target, sequence,
     * Opus length with the terminator bit, payload) into {@code outPacket}. The wire format
     * lives only in Rust, shared with the AAudio TX path. Returns the length, or -1.
     */
    public static int buildOpusVoicePacket(int targetId, long seq, byte[] opus, int opusLen,
                                           boolean terminator, byte[] outPacket) {
        if (!NativeAudio.isAvailable() || opus == null || outPacket == null || opusLen < 0
                || opusLen > opus.length) {
            return -1;
        }
        return NativeAudio.nativeBuildOpusVoicePacket(
                targetId, seq, opus, opusLen, terminator, outPacket);
    }

    public static int txPipelineCtlGetInt(long handle, int request) {
        if (!NativeAudio.isAvailable() || handle == 0L) {
            return CodecNative.OPUS_BAD_ARG;
        }
        return NativeAudio.nativeTxPipelineCtlGetInt(handle, request);
    }

    public static void txPipelineDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeTxPipelineDestroy(handle);
        }
    }

    public static long aaudioInputCreate(int sampleRate, int framesPerPacket, int bitrate,
                                         boolean enableRnnoise, long udpHandle) {
        if (!NativeAudio.isAvailable()) {
            return 0L;
        }
        return NativeAudio.nativeAaudioInputCreate(sampleRate, framesPerPacket, bitrate, enableRnnoise, udpHandle);
    }

    public static void aaudioInputSetConfig(long handle, boolean transmitting, boolean muted,
                                            int targetId, float amplitudeBoost, long udpHandle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeAaudioInputSetConfig(handle, transmitting, muted, targetId, amplitudeBoost, udpHandle);
        }
    }

    public static boolean aaudioInputStart(long handle) {
        return NativeAudio.isAvailable() && handle != 0L && NativeAudio.nativeAaudioInputStart(handle);
    }

    public static void aaudioInputStop(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeAaudioInputStop(handle);
        }
    }

    public static int aaudioInputPollFallbackPacket(long handle, byte[] outPacket) {
        if (!NativeAudio.isAvailable() || handle == 0L || outPacket == null) {
            return 0;
        }
        return NativeAudio.nativeAaudioInputPollFallbackPacket(handle, outPacket);
    }

    public static long aaudioInputGetStats(long handle) {
        if (!NativeAudio.isAvailable() || handle == 0L) {
            return -1L;
        }
        return NativeAudio.nativeAaudioInputGetStats(handle);
    }

    public static void aaudioInputDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeAaudioInputDestroy(handle);
        }
    }
}
