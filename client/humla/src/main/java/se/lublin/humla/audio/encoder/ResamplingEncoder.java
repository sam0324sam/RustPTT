/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.humla.audio.encoder;

import java.nio.BufferUnderflowException;

import se.lublin.humla.audio.CodecNative;
import se.lublin.humla.exception.NativeAudioException;

/**
 * Wraps around another encoder, resampling up/down all input using the Speex resampler.
 * Created by andrew on 16/04/14.
 */
public class ResamplingEncoder implements IEncoder {
    private static final int SPEEX_RESAMPLE_QUALITY = 3;

    private IEncoder mEncoder;
    private long mResamplerHandle;
    private final int mInputSampleRate;
    private final int mTargetSampleRate;
    private final int mTargetFrameSize;
    private final short[] mResampleBuffer;

    public ResamplingEncoder(IEncoder encoder, int channels, int inputSampleRate, int targetFrameSize, int targetSampleRate) {
        mEncoder = encoder;
        mInputSampleRate = inputSampleRate;
        mTargetSampleRate = targetSampleRate;
        mTargetFrameSize = targetFrameSize;
        mResampleBuffer = new short[mTargetFrameSize];
        mResamplerHandle = CodecNative.speexResamplerCreate(
                channels, inputSampleRate, targetSampleRate, SPEEX_RESAMPLE_QUALITY);
    }

    @Override
    public int encode(short[] input, int inputSize) throws NativeAudioException {
        if (mResamplerHandle != 0L) {
            int inSamples = Math.min(inputSize, input.length);
            CodecNative.speexResamplerProcessInt(
                    mResamplerHandle, 0, input, inSamples, mResampleBuffer, mTargetFrameSize);
        }
        return mEncoder.encode(mResampleBuffer, mTargetFrameSize);
    }

    @Override
    public int getBufferedFrames() {
        return mEncoder.getBufferedFrames();
    }

    @Override
    public boolean isReady() {
        return mEncoder.isReady();
    }

    @Override
    public int writeVoicePacket(int targetId, long sequence, byte[] outPacket)
            throws BufferUnderflowException {
        return mEncoder.writeVoicePacket(targetId, sequence, outPacket);
    }

    @Override
    public void terminate() throws NativeAudioException {
        mEncoder.terminate();
    }

    public void setEncoder(IEncoder encoder) {
        if (mEncoder != null) {
            mEncoder.destroy();
        }
        mEncoder = encoder;
    }

    @Override
    public void destroy() {
        if (mResamplerHandle != 0L) {
            CodecNative.speexResamplerDestroy(mResamplerHandle);
            mResamplerHandle = 0L;
        }
        if (mEncoder != null) {
            mEncoder.destroy();
            mEncoder = null;
        }
    }
}
