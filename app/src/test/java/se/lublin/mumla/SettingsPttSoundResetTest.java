package se.lublin.mumla;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

public class SettingsPttSoundResetTest {

    /** In-memory SharedPreferences built from dynamic proxies (android.jar is stubbed in unit tests). */
    private static SharedPreferences fake(Map<String, Object> data, int[] applyCount) {
        InvocationHandler editorHandler = new InvocationHandler() {
            private final Map<String, Object> pending = new HashMap<>();

            @Override
            public Object invoke(Object proxy, Method m, Object[] a) {
                switch (m.getName()) {
                    case "remove":
                        pending.put((String) a[0], null);
                        return proxy;
                    case "putBoolean":
                        pending.put((String) a[0], a[1]);
                        return proxy;
                    case "apply":
                        for (Map.Entry<String, Object> e : pending.entrySet()) {
                            if (e.getValue() == null) {
                                data.remove(e.getKey());
                            } else {
                                data.put(e.getKey(), e.getValue());
                            }
                        }
                        pending.clear();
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
    public void clearsStoredFalseOnceSoTheDefaultOnApplies() {
        Map<String, Object> data = new HashMap<>();
        data.put(Settings.PREF_PTT_SOUND, false);
        data.put("other", "keep");
        int[] applies = {0};
        Settings.resetPttSoundOnce(fake(data, applies));
        assertFalse(data.containsKey(Settings.PREF_PTT_SOUND));
        assertEquals(true, data.get(Settings.PREF_PTT_SOUND_RESET_DONE));
        assertTrue(data.containsKey("other"));
        assertEquals(1, applies[0]);
    }

    @Test
    public void keepsTheUsersLaterChoice() {
        Map<String, Object> data = new HashMap<>();
        data.put(Settings.PREF_PTT_SOUND, false);
        int[] applies = {0};
        Settings.resetPttSoundOnce(fake(data, applies));
        // The user turns the tone off again after the upgrade.
        data.put(Settings.PREF_PTT_SOUND, false);
        Settings.resetPttSoundOnce(fake(data, applies));
        assertEquals(false, data.get(Settings.PREF_PTT_SOUND));
        assertEquals(1, applies[0]);
    }

    @Test
    public void freshInstallOnlyWritesTheMarker() {
        Map<String, Object> data = new HashMap<>();
        int[] applies = {0};
        Settings.resetPttSoundOnce(fake(data, applies));
        assertEquals(1, data.size());
        assertTrue(data.containsKey(Settings.PREF_PTT_SOUND_RESET_DONE));
    }
}
