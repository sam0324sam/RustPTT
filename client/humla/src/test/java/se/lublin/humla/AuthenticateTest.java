package se.lublin.humla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.Collections;

import se.lublin.humla.model.Server;
import se.lublin.humla.protobuf.Mumble;

public class AuthenticateTest {

    @Test
    public void carriesTheDeviceIdAndAnOptionalName() {
        String id = "aaaaaaaa11111111aaaaaaaa11111111";
        Server unnamed = new Server(-1, "S", "example.invalid", 64738, null, "pw");
        Mumble.Authenticate auth = HumlaService.authenticate(unnamed, Collections.emptyList(), 1, id);
        assertEquals("", auth.getUsername());
        assertEquals("pw", auth.getPassword());
        assertEquals(id, auth.getRustpttDeviceId());
        assertEquals(1, auth.getRustpttRole());
        assertFalse(HumlaService.authenticate(unnamed, Collections.emptyList(), 1, null).hasRustpttDeviceId());
    }
}
