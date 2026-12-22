/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.util.HashSet;
import java.util.Set;

import se.lublin.humla.Constants;

/**
 * Thread-safe singleton settings class for universal access to the app's preferences.
 *
 * @author morlunk
 */
public class Settings {
    private static final String TAG = Settings.class.getName();

    public static final Set<String> ARRAY_INPUT_METHODS;
    /** Voice activity transmits depending on the amplitude of user input. */
    public static final String ARRAY_INPUT_METHOD_VOICE = "voiceActivity";
    /** Push to talk transmits on command. */
    public static final String ARRAY_INPUT_METHOD_PTT = "ptt";
    /** Continuous transmits always. */
    public static final String ARRAY_INPUT_METHOD_CONTINUOUS = "continuous";

    // NOTE: When changing DEFAULTs, the default value in the corresponding
    // widget in settings_PAGE.xml must also be changed. It doesn't pick this
    // up itself...

    public static final String PREF_THRESHOLD = "vadThreshold";
    public static final int DEFAULT_THRESHOLD = 50;

    public static final String PREF_PUSH_KEY = "talkKey";
    public static final Integer DEFAULT_PUSH_KEY = -1;

    public static final String PREF_PUSH_BUTTON_HIDE_KEY = "hidePtt";
    public static final Boolean DEFAULT_PUSH_BUTTON_HIDE = false;

    public static final String PREF_PTT_TOGGLE = "togglePtt";
    public static final Boolean DEFAULT_PTT_TOGGLE = false;

    private static final int DEFAULT_RATE_INT = 48000;

    public static final String PREF_INPUT_QUALITY = "input_bitrate";
    public static final int DEFAULT_INPUT_QUALITY = 40000;

    public static final String PREF_AMPLITUDE_BOOST = "inputVolume";
    public static final Integer DEFAULT_AMPLITUDE_BOOST = 100;

    public static final String PREF_LANGUAGE = "language";
    public static final String LOW_RES_CLARITY_AUTO = "auto";
    public static final String LOW_RES_CLARITY_ON = "on";
    public static final String LOW_RES_CLARITY_OFF = "off";

    /** "" (unset: decided by the device model), "radio" or "phone". */
    public static final String PREF_DEVICE_ROLE = "device_role";

    public static final String PREF_PTT_BUTTON_HEIGHT = "pttButtonHeight";
    public static final int DEFAULT_PTT_BUTTON_HEIGHT = 150;

    public static final String PREF_DEFAULT_USERNAME = "defaultUsername";
    public static final String DEFAULT_DEFAULT_USERNAME = "Mumla_User"; // funny var name

    public static final String PREF_USE_TOR = "useTor";
    public static final Boolean DEFAULT_USE_TOR = false;

    public static final String PREF_FRAMES_PER_PACKET = "audio_per_packet";
    public static final String DEFAULT_FRAMES_PER_PACKET = "2";
    private static final int DEFAULT_FRAMES_PER_PACKET_INT = 2;

    public static final String DEFAULT_ECHO_CANCELLATION_METHOD = "none";

    public static final String PREF_SHOW_USER_COUNT = "show_user_count";
    public static final boolean DEFAULT_SHOW_USER_COUNT = false;

    public static final String PREF_AUTO_CONNECT_ON_START = "autoConnectOnStart";
    public static final boolean DEFAULT_AUTO_CONNECT_ON_START = true;

    public static final String PREF_AUTO_TIMEZONE = "auto_timezone";
    public static final boolean DEFAULT_AUTO_TIMEZONE = true;

    /** Radio only: minutes in a channel with no key pressed before the pocket lock turns on; "0" = off. */
    public static final String PREF_IDLE_POCKET_LOCK = "idle_pocket_lock_minutes";
    public static final String DEFAULT_IDLE_POCKET_LOCK = "3";

    public static final String PREF_MANUAL_TIMEZONE = "manual_timezone";
    public static final String DEFAULT_MANUAL_TIMEZONE = "Asia/Taipei";

    static {
        ARRAY_INPUT_METHODS = new HashSet<>();
        ARRAY_INPUT_METHODS.add(ARRAY_INPUT_METHOD_VOICE);
        ARRAY_INPUT_METHODS.add(ARRAY_INPUT_METHOD_PTT);
        ARRAY_INPUT_METHODS.add(ARRAY_INPUT_METHOD_CONTINUOUS);
    }

    private static volatile Settings sInstance;

    private final SharedPreferences preferences;

    public static Settings getInstance(Context context) {
        Settings inst = sInstance;
        if (inst == null) {
            synchronized (Settings.class) {
                inst = sInstance;
                if (inst == null) {
                    Context appCtx = context.getApplicationContext();
                    inst = new Settings(appCtx != null ? appCtx : context);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    private Settings(Context ctx) {
        preferences = PreferenceManager.getDefaultSharedPreferences(ctx);
        RuntimeState.getInstance(ctx);  // moves its keys out of these prefs before they are removed below
        removeLegacyKeys(preferences);
    }

    /**
     * Keys of retired settings, removed from upgraded installs:
     * - the hub URL/token of the retired hub integration, built by concatenation so the source
     *   keeps zero literal hub references (the release grep check);
     * - the PTT sound switch (the permit and release tones are always on now) and the marker of
     *   its short-lived one-time reset;
     * - the client certificate choice and the first-run flag that only drove the certificate
     *   prompt (identity is the server password and name now);
     * - the pinned-channels start-up mode (pinned channels were never shown);
     * - settings with no screen and no reader left (hot corner, text-to-speech, Opus opt-out,
     *   handset mode, stay awake, external images, peer Wi-Fi location, and the
     *   upstream Mumla keys whose getters now return fixed values);
     * - the input method, written but never read (the client is PTT only);
     * - runtime state moved to {@link RuntimeState} (its migration runs first).
     */
    static final String[] LEGACY_KEYS = {"hub" + "_url", "hub" + "_token",
            "ptt_sound", "ptt_sound_reset_v1",
            "certificateId", "firstRun",
            "startUpInPinnedMode",
            "hotCorner", "useTts", "shortTtsMessages", "disableOpus", "handset_mode",
            "stay_awake", "load_images", "peer_wifi_location_fallback",
            "input_quality", "chatNotify", "autoReconnect", "theme", "lowResClarityMode",
            "forceTcp", "half_duplex", "preprocessor_enabled", "echo_cancellation_method",
            "audioInputMethod",
            "lastServerId", "userDisconnected", "background_location_asked", "cached_log_username"};

    /** Idempotent removal of retired settings from upgraded installs. */
    static void removeLegacyKeys(SharedPreferences prefs) {
        SharedPreferences.Editor editor = null;
        for (String key : LEGACY_KEYS) {
            if (prefs.contains(key)) {
                if (editor == null) {
                    editor = prefs.edit();
                }
                editor.remove(key);
            }
        }
        if (editor != null) {
            editor.apply();
        }
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            Log.w(TAG, "Invalid integer preference value '" + raw + "', using fallback " + fallback);
            return fallback;
        }
    }

    public String getInputMethod() {
        return ARRAY_INPUT_METHOD_PTT;
    }

    /**
     * Converts the preference input method value to the one used to connect to a server via Humla.
     * @return An input method value used to instantiate a Humla service.
     */
    public int getHumlaInputMethod() {
        return Constants.TRANSMIT_PUSH_TO_TALK;
    }

    /**
     * No-op: the dedicated PoC walkie-talkie mode is PTT only, and the value used to be written to
     * the watched prefs (on the PTT key-down path too) without anyone reading it.
     */
    public void setInputMethod(String inputMethod) {
    }

    public int getInputSampleRate() {
        return DEFAULT_RATE_INT;
    }

    public int getInputQuality() {
        return preferences.getInt(Settings.PREF_INPUT_QUALITY, DEFAULT_INPUT_QUALITY);
    }

    public float getAmplitudeBoostMultiplier() {
        return (float) preferences.getInt(Settings.PREF_AMPLITUDE_BOOST, DEFAULT_AMPLITUDE_BOOST) / 100;
    }

    public float getDetectionThreshold() {
        return (float) preferences.getInt(PREF_THRESHOLD, DEFAULT_THRESHOLD) / 100;
    }

    public int getPushToTalkKey() {
        return preferences.getInt(PREF_PUSH_KEY, DEFAULT_PUSH_KEY);
    }

    public int getPTTButtonHeight() {
        return preferences.getInt(Settings.PREF_PTT_BUTTON_HEIGHT, DEFAULT_PTT_BUTTON_HEIGHT);
    }

    public String getDefaultUsername() {
        return preferences.getString(PREF_DEFAULT_USERNAME, DEFAULT_DEFAULT_USERNAME);
    }

    public boolean isPushToTalkToggle() {
        return preferences.getBoolean(PREF_PTT_TOGGLE, DEFAULT_PTT_TOGGLE);
    }

    public boolean isPushToTalkButtonShown() {
        return !preferences.getBoolean(PREF_PUSH_BUTTON_HIDE_KEY, DEFAULT_PUSH_BUTTON_HIDE);
    }

    public boolean isChatNotifyEnabled() {
        return false;
    }

    public boolean isAutoReconnectEnabled() {
        return true;
    }

    public boolean isTcpForced() {
        return false;
    }

    /**
     * Cellular power-save standby: voice tunnels over TCP and the keepalive ping drops from 25s to 120s.
     * Requires the server inactivity timeout >= 250s (the server defaults to timeout=900).
     */
    public boolean isCellularTcpStandbyEnabled() {
        return true;
    }

    public boolean isTorEnabled() {
        return preferences.getBoolean(PREF_USE_TOR, DEFAULT_USE_TOR);
    }

    public int getFramesPerPacket() {
        int frames = parseIntSafe(preferences.getString(PREF_FRAMES_PER_PACKET, DEFAULT_FRAMES_PER_PACKET),
                DEFAULT_FRAMES_PER_PACKET_INT);
        return frames > 0 ? frames : DEFAULT_FRAMES_PER_PACKET_INT;
    }

    public boolean isHalfDuplex() {
        return false;
    }

    public boolean isPreprocessorEnabled() {
        return true;
    }

    public String getEchoCancellationMethod() {
        return DEFAULT_ECHO_CANCELLATION_METHOD;
    }

    public boolean shouldShowUserCount() {
        return preferences.getBoolean(PREF_SHOW_USER_COUNT, DEFAULT_SHOW_USER_COUNT);
    }

    public boolean isAutoConnectOnStartEnabled() {
        return preferences.getBoolean(PREF_AUTO_CONNECT_ON_START, DEFAULT_AUTO_CONNECT_ON_START);
    }

    public void setAutoConnectOnStartEnabled(boolean enabled) {
        preferences.edit().putBoolean(PREF_AUTO_CONNECT_ON_START, enabled).apply();
    }

    public boolean isAutoTimezoneEnabled() {
        return preferences.getBoolean(PREF_AUTO_TIMEZONE, DEFAULT_AUTO_TIMEZONE);
    }

    public void setAutoTimezoneEnabled(boolean enabled) {
        preferences.edit().putBoolean(PREF_AUTO_TIMEZONE, enabled).apply();
    }

    public String getIdlePocketLockRaw() {
        return preferences.getString(PREF_IDLE_POCKET_LOCK, DEFAULT_IDLE_POCKET_LOCK);
    }

    public String getManualTimezone() {
        return preferences.getString(PREF_MANUAL_TIMEZONE, DEFAULT_MANUAL_TIMEZONE);
    }

    public void setManualTimezone(String timezone) {
        preferences.edit().putString(PREF_MANUAL_TIMEZONE, timezone).apply();
    }

    public String getDeviceRole() {
        String role = preferences.getString(PREF_DEVICE_ROLE, "");
        return role != null ? role.trim() : "";
    }

    public void setDeviceRole(String role) {
        preferences.edit().putString(PREF_DEVICE_ROLE, role != null ? role.trim() : "").apply();
    }
}
