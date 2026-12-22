/*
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

package se.lublin.humla.protocol;

import se.lublin.humla.net.HumlaUDPMessageType;

/**
 * The voice state that TX and RX share for one audio session, moved out of
 * {@link AudioHandler} unchanged. It holds:
 * <ul>
 *     <li>our session id (RX: our own UserState updates);</li>
 *     <li>the codec of the current encoder;</li>
 *     <li>the voice target;</li>
 *     <li>the TX frame sequence, written into every voice packet header.</li>
 * </ul>
 * It lives exactly as long as its AudioHandler, so the sequence starts at 0 for each handler
 * (a new connection or an audio rebuild), as it always has.
 *
 * <p>Threading is unchanged. The target is volatile, since the service sets it while the record
 * thread reads it. The codec is set under the handler's locks. The sequence is written only on
 * the record thread.
 */
final class VoiceSession {
    private int mSession;
    private HumlaUDPMessageType mCodec;
    private volatile byte mTargetId;
    private int mFrameCounter;

    int session() {
        return mSession;
    }

    void setSession(int session) {
        mSession = session;
    }

    HumlaUDPMessageType codec() {
        return mCodec;
    }

    void setCodec(HumlaUDPMessageType codec) {
        mCodec = codec;
    }

    byte targetId() {
        return mTargetId;
    }

    void setTargetId(byte targetId) {
        mTargetId = targetId;
    }

    /** Counts frames that went into the encoder (encoded or padded at the end of a talk spurt). */
    void addFrames(int frames) {
        mFrameCounter += frames;
    }

    /** Header byte of an outgoing voice packet: the codec type and the 5-bit target. */
    int headerFlags() {
        int flags = 0;
        flags |= mCodec.ordinal() << 5;
        flags |= mTargetId & 0x1F;
        return flags;
    }

    /** Sequence number of a packet carrying the {@code bufferedFrames} most recent frames. */
    int sequenceFor(int bufferedFrames) {
        return mFrameCounter - bufferedFrames;
    }
}
