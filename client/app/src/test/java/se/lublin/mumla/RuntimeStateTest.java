package se.lublin.mumla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class RuntimeStateTest {

    @Test
    public void copiesOnlyTheMovedKeys() {
        Map<String, Object> old = new HashMap<>();
        old.put("lastServerId", 3L);
        old.put("userDisconnected", true);
        old.put("background_location_asked", true);
        old.put("cached_log_username", "radio-1");
        old.put("defaultUsername", "someone");  // a user setting: stays in Settings
        Map<String, Object> out = RuntimeState.valuesToMigrate(old, new HashMap<>());
        assertEquals(4, out.size());
        assertEquals(3L, out.get("lastServerId"));
        assertEquals(true, out.get("userDisconnected"));
        assertEquals(true, out.get("background_location_asked"));
        assertEquals("radio-1", out.get("cached_log_username"));
    }

    @Test
    public void doesNotOverwriteNewerRuntimeValues() {
        Map<String, Object> old = new HashMap<>();
        old.put("lastServerId", 3L);
        Map<String, Object> current = new HashMap<>();
        current.put("lastServerId", 9L);
        assertTrue(RuntimeState.valuesToMigrate(old, current).isEmpty());
    }

    @Test
    public void freshInstallMigratesNothing() {
        assertTrue(RuntimeState.valuesToMigrate(new HashMap<>(), new HashMap<>()).isEmpty());
        assertTrue(RuntimeState.valuesToMigrate(null, null).isEmpty());
    }

    @Test
    public void movedKeysAreRemovedFromTheUserPrefs() {
        List<String> legacy = Arrays.asList(Settings.LEGACY_KEYS);
        for (String key : RuntimeState.MOVED_KEYS) {
            assertTrue(key + " must be a legacy key of Settings", legacy.contains(key));
        }
    }
}
