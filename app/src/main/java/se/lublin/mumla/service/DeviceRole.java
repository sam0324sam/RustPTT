package se.lublin.mumla.service;

import android.content.Context;
import android.os.Build;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import se.lublin.mumla.Settings;

/**
 * Decides whether this install is a walkie-talkie radio or a phone, and announces it to the server.
 * The config file value ("radio" / "phone") wins; otherwise the hardware model decides.
 */
public final class DeviceRole {
    /** Role not declared (what a stock client sends). */
    public static final int UNDECLARED = 0;
    public static final int RADIO = 1;
    public static final int PHONE = 2;

    /** Build.MODEL values of the radios. The only place this list lives. */
    private static final Set<String> RADIO_MODELS =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList("G393")));

    private DeviceRole() {
    }

    public static boolean isRadioModel(String model) {
        return model != null && RADIO_MODELS.contains(model);
    }

    /**
     * @param configRole "radio", "phone", or anything else (treated as not configured)
     * @param model      Build.MODEL
     */
    public static int resolve(String configRole, String model) {
        if ("radio".equals(configRole)) {
            return RADIO;
        }
        if ("phone".equals(configRole)) {
            return PHONE;
        }
        return isRadioModel(model) ? RADIO : PHONE;
    }

    public static int current(Context context) {
        return resolve(Settings.getInstance(context).getDeviceRole(), Build.MODEL);
    }
}
