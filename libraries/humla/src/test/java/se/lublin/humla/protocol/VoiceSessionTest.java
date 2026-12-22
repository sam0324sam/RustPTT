package se.lublin.humla.protocol;

import org.junit.Test;

import se.lublin.humla.net.HumlaUDPMessageType;

import static org.junit.Assert.assertEquals;

public class VoiceSessionTest {

    @Test
    public void sequenceIsTheFrameCountBeforeTheBufferedFrames() {
        VoiceSession voice = new VoiceSession();
        assertEquals(0, voice.sequenceFor(0));
        // Two 20 ms frames per packet: the first packet carries frames 0 and 1.
        voice.addFrames(1);
        voice.addFrames(1);
        assertEquals(0, voice.sequenceFor(2));
        voice.addFrames(1);
        voice.addFrames(1);
        assertEquals(2, voice.sequenceFor(2));
        // Padding at the end of a talk spurt advances the sequence too.
        voice.addFrames(3);
        assertEquals(6, voice.sequenceFor(1));
    }

    @Test
    public void headerCarriesCodecAndFiveBitTarget() {
        VoiceSession voice = new VoiceSession();
        voice.setCodec(HumlaUDPMessageType.UDPVoiceOpus);
        assertEquals(HumlaUDPMessageType.UDPVoiceOpus.ordinal() << 5, voice.headerFlags());
        voice.setTargetId((byte) 3);
        assertEquals((HumlaUDPMessageType.UDPVoiceOpus.ordinal() << 5) | 3, voice.headerFlags());
        voice.setTargetId((byte) 0x3F);
        assertEquals((HumlaUDPMessageType.UDPVoiceOpus.ordinal() << 5) | 0x1F, voice.headerFlags());
        assertEquals(0x80, HumlaUDPMessageType.UDPVoiceOpus.ordinal() << 5);
    }

    @Test
    public void holdsSessionCodecAndTarget() {
        VoiceSession voice = new VoiceSession();
        voice.setSession(42);
        voice.setCodec(HumlaUDPMessageType.UDPVoiceOpus);
        voice.setTargetId((byte) 31);
        assertEquals(42, voice.session());
        assertEquals(HumlaUDPMessageType.UDPVoiceOpus, voice.codec());
        assertEquals(31, voice.targetId());
        voice.setTargetId((byte) 0);
        assertEquals(0, voice.targetId());
    }
}
