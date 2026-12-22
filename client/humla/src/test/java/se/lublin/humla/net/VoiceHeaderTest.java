package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VoiceHeaderTest {
    @Test
    public void typeIsTheTopThreeBitsOfTheHeader() {
        assertEquals(4, HumlaConnection.udpMessageTypeOrdinal((byte) 0x80));
        assertEquals(4, HumlaConnection.udpMessageTypeOrdinal((byte) 0x9F));
        assertEquals(1, HumlaConnection.udpMessageTypeOrdinal((byte) 0x20));
        assertEquals(7, HumlaConnection.udpMessageTypeOrdinal((byte) 0xE0));
    }

    @Test
    public void opusVoiceNeedsTheOpusTypeAndThreeBytes() {
        assertEquals(4, HumlaUDPMessageType.UDPVoiceOpus.ordinal());
        assertTrue(HumlaConnection.isOpusVoicePacket(new byte[]{(byte) 0x80, 1, 2}, 3));
        assertFalse(HumlaConnection.isOpusVoicePacket(new byte[]{(byte) 0x80, 1, 2}, 2));
        assertFalse(HumlaConnection.isOpusVoicePacket(new byte[]{(byte) 0x20, 1, 2}, 3));
        assertFalse(HumlaConnection.isOpusVoicePacket(new byte[]{(byte) 0x60, 1, 2}, 3));
    }
}
