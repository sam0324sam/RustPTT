package se.lublin.mumla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class SettingsLegacyKeysTest {

    /** In-memory SharedPreferences built from dynamic proxies (android.jar is stubbed in unit tests). */
    private static SharedPreferences fake(Map<String, Object> data, int[] applyCount) {
        InvocationHandler editorHandler = new InvocationHandler() {
            private final List<String> removed = new ArrayList<>();

            @Override
            public Object invoke(Object proxy, Method m, Object[] a) {
                switch (m.getName()) {
                    case "remove":
                        removed.add((String) a[0]);
                        return proxy;
                    case "apply":
                        for (String k : removed) {
                            data.remove(k);
                        }
                        removed.clear();
                        applyCount[0]++;
                        return null;
                    default:
                        throw new UnsupportedOperationException(m.getName());
                }
            }
        };
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class}, editorHandler);
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, m, a) -> {
                    switch (m.getName()) {
                        case "contains":
                            return data.containsKey((String) a[0]);
                        case "edit":
                            return editor;
                        default:
                            throw new UnsupportedOperationException(m.getName());
                    }
                });
    }

    @Test
    public void removesStaleKeysAndKeepsOthers() {
        Map<String, Object> data = new HashMap<>();
        data.put("hub" + "_url", "https://example.invalid");
        data.put("hub" + "_token", "not-a-real-token");
        data.put("other", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        assertFalse(data.containsKey("hub" + "_url"));
        assertFalse(data.containsKey("hub" + "_token"));
        assertTrue(data.containsKey("other"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void removesRetiredPttSoundSwitchAndItsResetMarker() {
        Map<String, Object> data = new HashMap<>();
        data.put("ptt_sound", false);
        data.put("ptt_sound_reset_v1", true);
        data.put("other", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        assertFalse(data.containsKey("ptt_sound"));
        assertFalse(data.containsKey("ptt_sound_reset_v1"));
        assertTrue(data.containsKey("other"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void removesRetiredCertificateChoiceAndFirstRunFlag() {
        Map<String, Object> data = new HashMap<>();
        data.put("certificateId", 3L);
        data.put("firstRun", false);
        data.put("defaultUsername", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        assertFalse(data.containsKey("certificateId"));
        assertFalse(data.containsKey("firstRun"));
        assertTrue(data.containsKey("defaultUsername"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void removesRetiredPinnedChannelsMode() {
        Map<String, Object> data = new HashMap<>();
        data.put("startUpInPinnedMode", true);
        data.put("other", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        assertFalse(data.containsKey("startUpInPinnedMode"));
        assertTrue(data.containsKey("other"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void removesSettingsWithNoScreenAndNoReader() {
        String[] retired = {"hotCorner", "useTts", "shortTtsMessages", "disableOpus", "handset_mode",
                "stay_awake", "load_images", "peer_wifi_location_fallback", "input_quality",
                "chatNotify", "autoReconnect", "theme", "lowResClarityMode", "forceTcp",
                "half_duplex", "preprocessor_enabled", "echo_cancellation_method"};
        Map<String, Object> data = new HashMap<>();
        for (String key : retired) {
            data.put(key, "stale");
        }
        data.put("useTor", false);
        data.put("defaultUsername", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        for (String key : retired) {
            assertFalse(key, data.containsKey(key));
        }
        assertTrue(data.containsKey("useTor"));
        assertTrue(data.containsKey("defaultUsername"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void idempotentAndNoWriteWhenAbsent() {
        Map<String, Object> data = new HashMap<>();
        data.put("other", "keep");
        int[] applies = {0};
        Settings.removeLegacyKeys(fake(data, applies));
        Settings.removeLegacyKeys(fake(data, applies));
        assertEquals(0, applies[0]);
        assertEquals(1, data.size());
    }
}
