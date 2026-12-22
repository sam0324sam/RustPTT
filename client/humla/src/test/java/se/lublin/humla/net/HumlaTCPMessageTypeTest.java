package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

public class HumlaTCPMessageTypeTest {
    @Test
    public void stockTypesKeepTheirOriginalIds() {
        HumlaTCPMessageType[] all = HumlaTCPMessageType.values();
        for (int i = 0; i <= 25; i++) {
            assertEquals(all[i].name(), i, all[i].wireId());
        }
        assertEquals(0, HumlaTCPMessageType.Version.wireId());
        assertEquals(3, HumlaTCPMessageType.Ping.wireId());
        assertEquals(25, HumlaTCPMessageType.SuggestConfig.wireId());
    }

    @Test
    public void rustpttTypes() {
        assertSame(HumlaTCPMessageType.RustpttLocation, HumlaTCPMessageType.fromWireId(100));
        assertSame(HumlaTCPMessageType.RustpttOta, HumlaTCPMessageType.fromWireId(101));
        assertSame(HumlaTCPMessageType.RustpttLog, HumlaTCPMessageType.fromWireId(102));
        assertSame(HumlaTCPMessageType.RustpttFloor, HumlaTCPMessageType.fromWireId(103));
        assertEquals(103, HumlaTCPMessageType.RustpttFloor.wireId());
    }

    @Test
    public void unknownIdsAreNull() {
        assertNull(HumlaTCPMessageType.fromWireId(26));
        assertNull(HumlaTCPMessageType.fromWireId(99));
        // HumlaTCP logs an unknown wire id ("Got unsupported messageType") and reads on: that is
        // how 88f5a999 clients skip RustpttFloor (103), and how this client skips newer types.
        assertNull(HumlaTCPMessageType.fromWireId(104));
        assertNull(HumlaTCPMessageType.fromWireId(-1));
    }

    @Test
    public void roundTrip() {
        for (HumlaTCPMessageType t : HumlaTCPMessageType.values()) {
            assertSame(t, HumlaTCPMessageType.fromWireId(t.wireId()));
        }
    }
}
