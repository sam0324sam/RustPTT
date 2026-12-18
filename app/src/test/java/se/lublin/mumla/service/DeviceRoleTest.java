package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DeviceRoleTest {
    @Test
    public void configRadioWins() {
        assertEquals(1, DeviceRole.resolve("radio", "Pixel 8"));
    }

    @Test
    public void configPhoneWins() {
        assertEquals(2, DeviceRole.resolve("phone", "G393"));
    }

    @Test
    public void emptyConfigFallsBackToModel() {
        assertEquals(1, DeviceRole.resolve("", "G393"));
    }

    @Test
    public void nullConfigOnPhoneModelIsPhone() {
        assertEquals(2, DeviceRole.resolve(null, "SM-S918B"));
    }

    @Test
    public void unknownConfigIsTreatedAsUnset() {
        assertEquals(1, DeviceRole.resolve("weird", "G393"));
        assertEquals(2, DeviceRole.resolve("weird", "Pixel 8"));
    }

    @Test
    public void radioModelList() {
        assertTrue(DeviceRole.isRadioModel("G393"));
        assertFalse(DeviceRole.isRadioModel("g393"));
        assertFalse(DeviceRole.isRadioModel(null));
    }
}
