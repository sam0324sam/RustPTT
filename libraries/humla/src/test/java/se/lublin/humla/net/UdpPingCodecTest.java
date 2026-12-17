package se.lublin.humla.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class UdpPingCodecTest {

    @Test
    public void udpPingVarintRoundTripsAndFitsMumble17Limit() {
        long[] timestamps = {
                0L,
                1L,
                127L,
                128L,
                16_383L,
                16_384L,
                2_097_151L,
                268_435_455L,
                1_000_000_000L,
                10_000_000_000L,
                Long.MAX_VALUE
        };

        for (long ts : timestamps) {
            byte[] encoded = HumlaConnection.encodeUdpPingPacket(ts);
            assertTrue("encoded length must be 2..=10 bytes (payload <= 9 for Mumble 1.7), got " + encoded.length,
                    encoded.length >= 2 && encoded.length <= 10);
            assertEquals("header byte must be UDPPing (0x20)",
                    (byte) (HumlaUDPMessageType.UDPPing.ordinal() << 5), encoded[0]);
            assertEquals("decoded timestamp must round-trip for ts=" + ts,
                    ts, HumlaConnection.decodeUdpPingTimestamp(encoded));
        }
    }

    @Test
    public void decodeUdpPingTimestampRejectsMalformedPackets() {
        assertEquals(-1L, HumlaConnection.decodeUdpPingTimestamp(null));
        assertEquals(-1L, HumlaConnection.decodeUdpPingTimestamp(new byte[0]));
        assertEquals(-1L, HumlaConnection.decodeUdpPingTimestamp(new byte[]{0x20}));
        // Truncated 2-byte varint header (0x80 expects 1 more byte)
        assertEquals(-1L, HumlaConnection.decodeUdpPingTimestamp(new byte[]{0x20, (byte) 0x80}));
    }

    @Test
    public void nativeRxStatsSyncUpdatesCryptStateCounters() {
        CryptState crypt = new CryptState();
        assertEquals(0L, crypt.getGood());

        crypt.setNativeRxStats(42L, 3L, 1L, 2L);
        assertEquals(42L, crypt.getGood());
        assertEquals(3L, crypt.getLate());
        assertEquals(1L, crypt.getLost());
        assertEquals(2L, crypt.getRxDecryptErrors());
    }
}
