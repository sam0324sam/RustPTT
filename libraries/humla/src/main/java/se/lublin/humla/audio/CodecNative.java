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
 * Opus decoding and Speex resampling in {@code libmumla_native.so} (voice announcements and
 * the TX resampler).
 * The natives themselves stay declared on {@link NativeAudio}, whose JNI names the Rust
 * exports bind to; this facade holds the guarded wrappers its owners call.
 */
public final class CodecNative {
    private CodecNative() {
    }

    public static final int OPUS_OK = 0;
    public static final int OPUS_BAD_ARG = -1;
    public static final int OPUS_GET_BITRATE_REQUEST = 4003;
    public static final int RESAMPLER_ERR_SUCCESS = 0;

    public static long opusDecoderCreate(int sampleRate, int channels, int[] outError)
            throws NativeAudioException {
        NativeAudio.ensureLoaded();
        return NativeAudio.nativeOpusDecoderCreate(sampleRate, channels, outError);
    }

    public static int opusDecodeShort(long handle, byte[] data, int offset, int len,
                                      short[] outPcm, int frameSize, int decodeFec) {
        if (!NativeAudio.isAvailable() || handle == 0L || outPcm == null) {
            return OPUS_BAD_ARG;
        }
        return NativeAudio.nativeOpusDecodeShort(handle, data, offset, len, outPcm, frameSize, decodeFec);
    }

    public static void opusDecoderDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeOpusDecoderDestroy(handle);
        }
    }

    public static long speexResamplerCreate(int channels, int inRate, int outRate, int quality) {
        if (!NativeAudio.isAvailable()) {
            return 0L;
        }
        return NativeAudio.nativeSpeexResamplerCreate(channels, inRate, outRate, quality);
    }

    public static int speexResamplerProcessInt(long handle, int channelIndex, short[] inPcm, int inLen,
                                               short[] outPcm, int outLen) {
        if (!NativeAudio.isAvailable() || handle == 0L || inPcm == null || outPcm == null) {
            return -1;
        }
        return NativeAudio.nativeSpeexResamplerProcessInt(handle, channelIndex, inPcm, inLen, outPcm, outLen);
    }

    public static void speexResamplerDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeSpeexResamplerDestroy(handle);
        }
    }
}
