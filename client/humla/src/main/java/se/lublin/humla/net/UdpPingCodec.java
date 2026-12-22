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

package se.lublin.humla.net;

/**
 * The legacy UDP ping packet: a one-byte header and the sender's timestamp as a Mumble varint.
 * Moved out of {@link HumlaConnection} unchanged.
 */
final class UdpPingCodec {
    private UdpPingCodec() {
    }

    static byte[] encode(long timestampUs) {
        byte[] buf = new byte[10]; // 1-byte header + up to 9-byte Mumble varint (Mumble 1.5/1.7 requires payload <= 9 bytes)
        PacketBuffer pb = new PacketBuffer(buf, buf.length);
        pb.append((HumlaUDPMessageType.UDPPing.ordinal() << 5) & 0xFF);
        pb.writeLong(Math.max(0L, timestampUs));
        return java.util.Arrays.copyOf(buf, pb.size());
    }

    /** The timestamp of a received UDP ping, or -1 if the packet is malformed. */
    static long decodeTimestamp(byte[] data) {
        if (data == null || data.length < 2) {
            return -1L;
        }
        try {
            PacketBuffer pb = new PacketBuffer(data, 1, data.length - 1);
            return pb.readLong();
        } catch (RuntimeException e) {
            return -1L;
        }
    }
}
