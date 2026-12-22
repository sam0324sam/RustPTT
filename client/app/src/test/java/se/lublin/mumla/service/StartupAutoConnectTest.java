package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import se.lublin.humla.model.Server;

public class StartupAutoConnectTest {
    private static Server server(long id, String name) {
        return new Server(id, name, name + ".example", 64738, "u", "");
    }

    private final List<Server> servers = Arrays.asList(server(1, "beijing"), server(2, "nas"), server(3, "wan"));

    @Test
    public void picksTheLastServerUsed() {
        assertEquals("nas", StartupAutoConnect.pickTarget(servers, 2).getName());
    }

    @Test
    public void fallsBackToTheFirstServerWhenTheLastIsGoneOrUnset() {
        assertEquals("beijing", StartupAutoConnect.pickTarget(servers, 99).getName());
        assertEquals("beijing", StartupAutoConnect.pickTarget(servers, -1).getName());
    }

    @Test
    public void noServersNoTarget() {
        assertNull(StartupAutoConnect.pickTarget(Collections.emptyList(), 1));
        assertNull(StartupAutoConnect.pickTarget(null, 1));
    }

    @Test
    public void connectsOnlyWhenEverythingAllows() {
        assertTrue(StartupAutoConnect.shouldConnect(true, false, true, true));
        assertFalse("auto-connect off", StartupAutoConnect.shouldConnect(false, false, true, true));
        assertFalse("user disconnected by hand", StartupAutoConnect.shouldConnect(true, true, true, true));
        assertFalse("already connected or connecting", StartupAutoConnect.shouldConnect(true, false, false, true));
        assertFalse("no microphone permission", StartupAutoConnect.shouldConnect(true, false, true, false));
    }
}
