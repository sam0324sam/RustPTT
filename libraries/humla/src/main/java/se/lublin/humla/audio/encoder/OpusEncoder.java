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

import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;

import se.lublin.humla.audio.CodecNative;
import se.lublin.humla.audio.TxEngineNative;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.PacketBuffer;

/**
 * Opus through the fused Rust TX pipeline (HPF + wind guard + peak limiter + Opus); the only
 * TX encoder. Created by andrew on 08/12/14.
 */
public class OpusEncoder implements IEncoder {
    private final byte[] mBuffer;
    private final short[] mSilenceFrame;
    private final int mFramesPerPacket;
    private final int mFrameSize;

    // Stateful
    private int mBufferedFrames;
    private int mEncodedLength;
    private boolean mTerminated;

    private long mHandle;

    public OpusEncoder(int sampleRate, int channels, int frameSize, int framesPerPacket,
                       int bitrate, int maxBufferSize) throws NativeAudioException {
        mBuffer = new byte[maxBufferSize];
        mSilenceFrame = new short[frameSize];
        mFramesPerPacket = framesPerPacket;
        mFrameSize = frameSize;
        mBufferedFrames = 0;
        mEncodedLength = 0;
        mTerminated = false;

        mHandle = TxEngineNative.txPipelineCreate(
                sampleRate, channels, frameSize, framesPerPacket, bitrate, true);
        if (mHandle == 0L) {
            throw new NativeAudioException("Unified TX pipeline initialization failed");
        }
    }

    @Override
    public int encode(short[] input, int inputSize) throws NativeAudioException {
        if (mBufferedFrames >= mFramesPerPacket) {
            throw new BufferOverflowException();
        }

        if (inputSize != mFrameSize) {
            throw new IllegalArgumentException("This Opus encoder implementation requires a " +
                    "constant frame size.");
        }

        mTerminated = false;
        int result = TxEngineNative.txPipelineEncode(mHandle, input, mFrameSize, mBuffer, mBuffer.length);
        if (result < 0) {
            throw new NativeAudioException("TX pipeline encoding failed with error: " + result);
        }
        if (result == 0) {
            mBufferedFrames++;
            return 0;
        }
        mBufferedFrames = mFramesPerPacket;
        mEncodedLength = result;
        return result;
    }

    private int encode() throws NativeAudioException {
        if (mBufferedFrames == 0) {
            // Zero-pad one frame when terminating with an empty buffer so receiver gets terminator bit.
            int pushRes = TxEngineNative.txPipelineEncode(mHandle, mSilenceFrame, mFrameSize, mBuffer, mBuffer.length);
            if (pushRes < 0) {
                throw new NativeAudioException("TX pipeline silence push failed: " + pushRes);
            }
            if (pushRes > 0) {
                mBufferedFrames = mFramesPerPacket;
                mEncodedLength = pushRes;
                return pushRes;
            }
        }
        int result = TxEngineNative.txPipelineFlush(mHandle, mBuffer, mBuffer.length);
        if (result < 0) {
            throw new NativeAudioException("TX pipeline flush failed with error: " + result);
        }
        mBufferedFrames = mFramesPerPacket;
        mEncodedLength = result;
        return result;
    }

    @Override
    public int getBufferedFrames() {
        return mBufferedFrames;
    }

    @Override
    public boolean isReady() {
        return mEncodedLength > 0;
    }

    @Override
    public void getEncodedData(PacketBuffer packetBuffer) throws BufferUnderflowException {
        if (!isReady()) {
            throw new BufferUnderflowException();
        }

        int size = mEncodedLength;
        if (mTerminated) {
            size |= 1 << 13;
        }
        packetBuffer.writeLong(size);
        packetBuffer.append(mBuffer, mEncodedLength);

        mBufferedFrames = 0;
        mEncodedLength = 0;
        mTerminated = false;
    }

    @Override
    public void terminate() throws NativeAudioException {
        mTerminated = true;
        if (!isReady()) {
            // Encode remaining audio (or a zero-padded tail packet if mBufferedFrames == 0)
            // so the receiver always gets the Opus terminator bit and ends immediately.
            encode();
        }
    }

    public int getBitrate() {
        return TxEngineNative.txPipelineCtlGetInt(mHandle, CodecNative.OPUS_GET_BITRATE_REQUEST);
    }

    @Override
    public void destroy() {
        if (mHandle != 0L) {
            TxEngineNative.txPipelineDestroy(mHandle);
            mHandle = 0L;
        }
    }
}
