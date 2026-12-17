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

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.PacketBuffer;

/**
 * Wrapper performing preprocessing options on the nested encoder.
 * Prefers pure-Rust RNNoise (48 kHz / 480-sample AI noise suppression) and falls back to Speex
 * preprocessor for non-48kHz frame geometries.
 * Created by andrew on 17/04/14.
 */
public class PreprocessingEncoder implements IEncoder {
    private static final int RNNOISE_SAMPLE_RATE = 48_000;
    private static final int RNNOISE_FRAME_SIZE = 480;

    private IEncoder mEncoder;
    private long mRnnoiseHandle;
    private long mHandle;
    private final int mFrameSize;

    public PreprocessingEncoder(IEncoder encoder, int frameSize, int sampleRate) {
        mEncoder = encoder;
        mFrameSize = frameSize;
        if (sampleRate == RNNOISE_SAMPLE_RATE && frameSize == RNNOISE_FRAME_SIZE) {
            try {
                mRnnoiseHandle = NativeAudio.rnnoiseCreate();
            } catch (NativeAudioException ignored) {
                mRnnoiseHandle = 0L;
            }
        }
        if (mRnnoiseHandle == 0L) {
            mHandle = NativeAudio.speexPreprocessCreate(frameSize, sampleRate);
            if (mHandle != 0L) {
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_VAD, 0);
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_AGC, 1);
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_DENOISE, 1);
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_DEREVERB, 1);

                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_AGC_TARGET, 30000);

                // Maximum ambient noise attenuation: -30 dB for heavy vehicle/wind noise rejection
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, -30);

                // Increase VAD difficulty
                NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_PROB_START, 99);
            }
        }
    }

    @Override
    public int encode(short[] input, int inputSize) throws NativeAudioException {
        int processLen = Math.min(inputSize, mFrameSize);
        if (mRnnoiseHandle != 0L && processLen == RNNOISE_FRAME_SIZE) {
            NativeAudio.rnnoiseProcess(mRnnoiseHandle, input, processLen);
        } else if (mHandle != 0L) {
            NativeAudio.speexPreprocessRun(mHandle, input, processLen);
        }
        return mEncoder.encode(input, inputSize);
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
    public void getEncodedData(PacketBuffer packetBuffer) throws BufferUnderflowException {
        mEncoder.getEncodedData(packetBuffer);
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
        if (mRnnoiseHandle != 0L) {
            NativeAudio.rnnoiseDestroy(mRnnoiseHandle);
            mRnnoiseHandle = 0L;
        }
        if (mHandle != 0L) {
            NativeAudio.speexPreprocessDestroy(mHandle);
            mHandle = 0L;
        }
        if (mEncoder != null) {
            mEncoder.destroy();
            mEncoder = null;
        }
    }
}
