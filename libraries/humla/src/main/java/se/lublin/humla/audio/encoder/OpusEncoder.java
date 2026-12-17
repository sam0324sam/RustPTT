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
import java.util.Arrays;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.PacketBuffer;

/**
 * Created by andrew on 08/12/14.
 */
public class OpusEncoder implements IEncoder {
    private final byte[] mBuffer;
    private final short[] mAudioBuffer;
    private final short[] mSilenceFrame;
    private final int mFramesPerPacket;
    private final int mFrameSize;
    private final boolean mUseTxPipeline;

    // Stateful
    private int mBufferedFrames;
    private int mEncodedLength;
    private boolean mTerminated;

    private long mHandle;

    public OpusEncoder(int sampleRate, int channels, int frameSize, int framesPerPacket,
                       int bitrate, int maxBufferSize) throws NativeAudioException {
        this(sampleRate, channels, frameSize, framesPerPacket, bitrate, maxBufferSize, false);
    }

    public OpusEncoder(int sampleRate, int channels, int frameSize, int framesPerPacket,
                       int bitrate, int maxBufferSize, boolean enableRnnoise) throws NativeAudioException {
        mBuffer = new byte[maxBufferSize];
        mSilenceFrame = new short[frameSize];
        mFramesPerPacket = framesPerPacket;
        mFrameSize = frameSize;
        mBufferedFrames = 0;
        mEncodedLength = 0;
        mTerminated = false;
        mUseTxPipeline = enableRnnoise;

        if (mUseTxPipeline) {
            mAudioBuffer = null;
            mHandle = NativeAudio.txPipelineCreate(
                    sampleRate, channels, frameSize, framesPerPacket, bitrate, true);
            if (mHandle == 0L) {
                throw new NativeAudioException("Unified TX pipeline initialization failed");
            }
            return;
        }

        mAudioBuffer = new short[framesPerPacket * frameSize];
        int[] error = new int[1];
        mHandle = NativeAudio.opusEncoderCreate(sampleRate, channels, NativeAudio.OPUS_APPLICATION_VOIP, error);
        if (mHandle == 0L || error[0] < 0) {
            if (mHandle != 0L) {
                NativeAudio.opusEncoderDestroy(mHandle);
                mHandle = 0L;
            }
            throw new NativeAudioException("Opus encoder initialization failed with error: " + error[0]);
        }
        // VBR: better speech quality than CBR at the same average bitrate (matches the Rust TX pipeline).
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_VBR_REQUEST, 1);
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_BITRATE_REQUEST, bitrate);
        // Tuned for low-end ARM (msm8909go) PoC voice transmission: lower CPU load + packet-loss resilience
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_COMPLEXITY_REQUEST, 4);
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_SIGNAL_REQUEST, NativeAudio.OPUS_SIGNAL_VOICE);
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_INBAND_FEC_REQUEST, 1);
        NativeAudio.opusEncoderCtlSetInt(mHandle, NativeAudio.OPUS_SET_PACKET_LOSS_PERC_REQUEST, 5);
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
        if (mUseTxPipeline) {
            int result = NativeAudio.txPipelineEncode(mHandle, input, mFrameSize, mBuffer, mBuffer.length);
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

        System.arraycopy(input, 0, mAudioBuffer, mFrameSize * mBufferedFrames, mFrameSize);
        mBufferedFrames++;

        if (mBufferedFrames == mFramesPerPacket) {
            return encode();
        }
        return 0;
    }

    private int encode() throws NativeAudioException {
        if (mUseTxPipeline) {
            if (mBufferedFrames == 0) {
                // Zero-pad one frame when terminating with an empty buffer so receiver gets terminator bit.
                int pushRes = NativeAudio.txPipelineEncode(mHandle, mSilenceFrame, mFrameSize, mBuffer, mBuffer.length);
                if (pushRes < 0) {
                    throw new NativeAudioException("TX pipeline silence push failed: " + pushRes);
                }
                if (pushRes > 0) {
                    mBufferedFrames = mFramesPerPacket;
                    mEncodedLength = pushRes;
                    return pushRes;
                }
            }
            int result = NativeAudio.txPipelineFlush(mHandle, mBuffer, mBuffer.length);
            if (result < 0) {
                throw new NativeAudioException("TX pipeline flush failed with error: " + result);
            }
            mBufferedFrames = mFramesPerPacket;
            mEncodedLength = result;
            return result;
        }

        if (mBufferedFrames < mFramesPerPacket) {
            // If encoding is done before enough frames are buffered, fill rest of packet.
            Arrays.fill(mAudioBuffer, mFrameSize * mBufferedFrames, mAudioBuffer.length, (short) 0);
            mBufferedFrames = mFramesPerPacket;
        }
        int result = NativeAudio.opusEncode(mHandle, mAudioBuffer, mFrameSize * mBufferedFrames,
                mBuffer, mBuffer.length);
        if (result < 0) {
            throw new NativeAudioException("Opus encoding failed with error: " + result);
        }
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
        if (mUseTxPipeline) {
            return NativeAudio.txPipelineCtlGetInt(mHandle, NativeAudio.OPUS_GET_BITRATE_REQUEST);
        }
        return NativeAudio.opusEncoderCtlGetInt(mHandle, NativeAudio.OPUS_GET_BITRATE_REQUEST);
    }

    @Override
    public void destroy() {
        if (mHandle != 0L) {
            if (mUseTxPipeline) {
                NativeAudio.txPipelineDestroy(mHandle);
            } else {
                NativeAudio.opusEncoderDestroy(mHandle);
            }
            mHandle = 0L;
        }
    }
}
