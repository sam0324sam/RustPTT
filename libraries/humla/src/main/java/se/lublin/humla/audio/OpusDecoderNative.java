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
 * One native Opus decoder, owned by its caller: use it in try-with-resources so the native
 * object is always freed. Callers outside humla (voice announcements) never see the handle.
 * Not thread-safe; one thread decodes at a time.
 */
public final class OpusDecoderNative implements AutoCloseable {
    private long mHandle;

    private OpusDecoderNative(long handle) {
        mHandle = handle;
    }

    /** Creates a decoder for {@code sampleRate} Hz and {@code channels} channels. */
    public static OpusDecoderNative open(int sampleRate, int channels) throws NativeAudioException {
        int[] err = new int[1];
        long handle = CodecNative.opusDecoderCreate(sampleRate, channels, err);
        if (handle == 0L || err[0] < 0) {
            CodecNative.opusDecoderDestroy(handle);
            throw new NativeAudioException("Opus decoder creation failed: " + err[0]);
        }
        return new OpusDecoderNative(handle);
    }

    /**
     * Decodes {@code len} bytes at {@code offset} of {@code data} into {@code outPcm} (at most
     * {@code frameSize} samples per channel). Returns the decoded samples per channel, or a
     * negative Opus error.
     */
    public int decode(byte[] data, int offset, int len, short[] outPcm, int frameSize) {
        return CodecNative.opusDecodeShort(mHandle, data, offset, len, outPcm, frameSize, 0);
    }

    @Override
    public void close() {
        long handle = mHandle;
        mHandle = 0L;
        CodecNative.opusDecoderDestroy(handle);
    }
}
