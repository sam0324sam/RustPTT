package se.lublin.humla.test;

import junit.framework.TestCase;

import java.nio.ByteBuffer;
import java.util.Arrays;

import se.lublin.humla.net.PacketBuffer;

/**
 * Unit tests for {@link PacketBuffer} varint, 64-bit long, double, float, and zero-GC copy helpers.
 */
public class PacketBufferTest extends TestCase {

    public void testWriteReadLongVarintAllRanges() {
        long[] values = {
                0L,
                1L,
                0x7FL,
                0x80L,
                0x3FFFL,
                0x4000L,
                0x1FFFFFL,
                0x200000L,
                0x0FFFFFFFL,
                0x10000000L,
                0x7FFFFFFFL,
                0x80000000L,           // 32-bit unsigned top-bit set (previously sign-extended!)
                0xFFFFFFFFL,           // max 32-bit unsigned
                0x100000000L,          // 64-bit 0xF4 path (previously shifted mod 32!)
                0x123456789ABCDEF0L,   // full 64-bit value
                Long.MAX_VALUE,
                -1L,                   // 0xFC shortcase
                -2L,
                -3L,
                -4L,
                -5L,                   // 0xF8 negated varint
                -1000L,
                -0xFFFFFFFEL,
                -0x100000001L,         // negative beyond 32-bit complement -> 0xF4 64-bit
                Long.MIN_VALUE
        };

        for (long expected : values) {
            PacketBuffer pb = PacketBuffer.allocate(32);
            pb.writeLong(expected);
            pb.rewind();
            long actual = pb.readLong();
            assertEquals("Round-trip mismatch for value " + expected + " (0x" + Long.toHexString(expected) + ")",
                    expected, actual);
        }
    }

    public void testWriteReadDouble() {
        double[] values = {
                0.0,
                -0.0,
                1.0,
                -1.0,
                Math.PI,
                -123456.7890123,
                Double.MAX_VALUE,
                Double.MIN_VALUE
        };

        for (double expected : values) {
            PacketBuffer pb = PacketBuffer.allocate(16);
            pb.writeDouble(expected);
            pb.rewind();
            double actual = pb.readDouble();
            assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual));
        }
    }

    public void testWriteReadFloat() {
        float[] values = {0.0f, 1.5f, -42.25f, Float.MAX_VALUE};
        for (float expected : values) {
            PacketBuffer pb = PacketBuffer.allocate(8);
            pb.writeFloat(expected);
            pb.rewind();
            assertEquals(Float.floatToIntBits(expected), Float.floatToIntBits(pb.readFloat()));
        }
    }

    public void testReadBytesAndCopyTo() {
        byte[] src = {10, 20, 30, 40, 50, 60};
        PacketBuffer pb = new PacketBuffer(src, src.length);
        pb.skip(1);

        byte[] dst = new byte[3];
        pb.readBytes(dst, 0, 3);
        assertTrue(Arrays.equals(new byte[]{20, 30, 40}, dst));

        ByteBuffer direct = ByteBuffer.allocateDirect(4);
        pb.copyTo(direct, 2);
        direct.flip();
        assertEquals(2, direct.remaining());
        assertEquals(50, direct.get());
        assertEquals(60, direct.get());
    }
}
