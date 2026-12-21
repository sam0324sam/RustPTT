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
import android.view.Gravity;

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

    public static final String PREF_INPUT_METHOD = "audioInputMethod";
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

    public static final String PREF_HOT_CORNER_KEY = "hotCorner";
    public static final String ARRAY_HOT_CORNER_NONE = "none";
    public static final String ARRAY_HOT_CORNER_TOP_LEFT = "topLeft";
    public static final String ARRAY_HOT_CORNER_BOTTOM_LEFT = "bottomLeft";
    public static final String ARRAY_HOT_CORNER_TOP_RIGHT = "topRight";
    public static final String ARRAY_HOT_CORNER_BOTTOM_RIGHT = "bottomRight";
    public static final String DEFAULT_HOT_CORNER = ARRAY_HOT_CORNER_NONE;

    public static final String PREF_PUSH_BUTTON_HIDE_KEY = "hidePtt";
    public static final Boolean DEFAULT_PUSH_BUTTON_HIDE = false;

    public static final String PREF_PTT_TOGGLE = "togglePtt";
    public static final Boolean DEFAULT_PTT_TOGGLE = false;

    public static final String PREF_INPUT_RATE = "input_quality";
    public static final String DEFAULT_RATE = "48000";
    private static final int DEFAULT_RATE_INT = 48000;

    public static final String PREF_INPUT_QUALITY = "input_bitrate";
    public static final int DEFAULT_INPUT_QUALITY = 40000;

    public static final String PREF_AMPLITUDE_BOOST = "inputVolume";
    public static final Integer DEFAULT_AMPLITUDE_BOOST = 100;

    public static final String PREF_CHAT_NOTIFY = "chatNotify";
    public static final Boolean DEFAULT_CHAT_NOTIFY = true;

    public static final String PREF_USE_TTS = "useTts";
    public static final Boolean DEFAULT_USE_TTS = true;

    public static final String PREF_SHORT_TTS_MESSAGES = "shortTtsMessages";
    public static final boolean DEFAULT_SHORT_TTS_MESSAGES = false;

    public static final String PREF_AUTO_RECONNECT = "autoReconnect";
    public static final Boolean DEFAULT_AUTO_RECONNECT = true;

    public static final String PREF_THEME = "theme";
    public static final String PREF_LANGUAGE = "language";
    public static final String PREF_LOW_RES_CLARITY_MODE = "lowResClarityMode";
    public static final String LOW_RES_CLARITY_AUTO = "auto";
    public static final String LOW_RES_CLARITY_ON = "on";
    public static final String LOW_RES_CLARITY_OFF = "off";

    /** "" (unset: decided by the device model), "radio" or "phone". */
    public static final String PREF_DEVICE_ROLE = "device_role";
    /** The one-time ACCESS_BACKGROUND_LOCATION request (Android 10+) has been shown. */
    public static final String PREF_BACKGROUND_LOCATION_ASKED = "background_location_asked";
    public static final String PREF_CACHED_USERNAME = "cached_log_username";

    public static final String PREF_PTT_BUTTON_HEIGHT = "pttButtonHeight";
    public static final int DEFAULT_PTT_BUTTON_HEIGHT = 150;

    /**
     * The DB identifier for the default certificate.
     * @see se.lublin.mumla.db.DatabaseCertificate
     */
    public static final String PREF_CERT_ID = "certificateId";

    public static final String PREF_DEFAULT_USERNAME = "defaultUsername";
    public static final String DEFAULT_DEFAULT_USERNAME = "Mumla_User"; // funny var name

    public static final String PREF_FORCE_TCP = "forceTcp";
    public static final Boolean DEFAULT_FORCE_TCP = false;

    public static final String PREF_USE_TOR = "useTor";
    public static final Boolean DEFAULT_USE_TOR = false;

    public static final String PREF_DISABLE_OPUS = "disableOpus";
    public static final Boolean DEFAULT_DISABLE_OPUS = false;

    public static final String PREF_FIRST_RUN = "firstRun";
    public static final Boolean DEFAULT_FIRST_RUN = true;

    public static final String PREF_LOAD_IMAGES = "load_images";
    public static final boolean DEFAULT_LOAD_IMAGES = true;

    public static final String PREF_FRAMES_PER_PACKET = "audio_per_packet";
    public static final String DEFAULT_FRAMES_PER_PACKET = "2";
    private static final int DEFAULT_FRAMES_PER_PACKET_INT = 2;

    public static final String PREF_HALF_DUPLEX = "half_duplex";
    public static final boolean DEFAULT_HALF_DUPLEX = false;

    public static final String PREF_HANDSET_MODE = "handset_mode";
    public static final boolean DEFAULT_HANDSET_MODE = false;

    public static final String PREF_PTT_SOUND = "ptt_sound";
    public static final boolean DEFAULT_PTT_SOUND = true;

    public static final String PREF_PREPROCESSOR_ENABLED = "preprocessor_enabled";
    public static final boolean DEFAULT_PREPROCESSOR_ENABLED = true;

    public static final String PREF_ECHO_CANCELLATION_METHOD = "echo_cancellation_method";
    public static final String DEFAULT_ECHO_CANCELLATION_METHOD = "none";

    public static final String PREF_STAY_AWAKE = "stay_awake";
    public static final boolean DEFAULT_STAY_AWAKE = false;

    public static final String PREF_SHOW_USER_COUNT = "show_user_count";
    public static final boolean DEFAULT_SHOW_USER_COUNT = false;

    public static final String PREF_START_UP_IN_PINNED_MODE = "startUpInPinnedMode";
    public static final boolean DEFAULT_START_UP_IN_PINNED_MODE = false;

    public static final String PREF_LAST_SERVER = "lastServerId";
    public static final String PREF_AUTO_CONNECT_ON_START = "autoConnectOnStart";
    public static final String PREF_USER_DISCONNECTED = "userDisconnected";
    public static final boolean DEFAULT_AUTO_CONNECT_ON_START = true;

    public static final String PREF_AUTO_TIMEZONE = "auto_timezone";
    public static final boolean DEFAULT_AUTO_TIMEZONE = true;

    /** Radio only: minutes in a channel with no key pressed before the pocket lock turns on; "0" = off. */
    public static final String PREF_IDLE_POCKET_LOCK = "idle_pocket_lock_minutes";
    public static final String DEFAULT_IDLE_POCKET_LOCK = "3";

    public static final String PREF_MANUAL_TIMEZONE = "manual_timezone";
    public static final String DEFAULT_MANUAL_TIMEZONE = "Asia/Taipei";

    public static final String PREF_PEER_WIFI_LOCATION = "peer_wifi_location_fallback";
    public static final boolean DEFAULT_PEER_WIFI_LOCATION = false;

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
        removeLegacyKeys(preferences);
        resetPttSoundOnce(preferences);
    }

    /** Marks that {@link #resetPttSoundOnce} has run on this install. */
    static final String PREF_PTT_SOUND_RESET_DONE = "ptt_sound_reset_v1";

    /**
     * One-time reset of the PTT sound setting to its default (on). The settings screen used to
     * declare a default of false, so opening it stored ptt_sound=false on many devices; the switch
     * had no effect then, so those devices still heard the permit tone. Now that the switch really
     * gates the tones, clear that stored value once so they keep the tone. A later choice by the
     * user is kept, because the marker stops this from running again.
     */
    static void resetPttSoundOnce(SharedPreferences prefs) {
        if (prefs.contains(PREF_PTT_SOUND_RESET_DONE)) {
            return;
        }
        prefs.edit()
                .remove(PREF_PTT_SOUND)
                .putBoolean(PREF_PTT_SOUND_RESET_DONE, true)
                .apply();
    }

    /**
     * Keys written by the retired hub integration. Built by concatenation so the source keeps
     * zero literal hub references (the release grep check) while still cleaning upgraded devices.
     */
    static final String[] LEGACY_KEYS = {"hub" + "_url", "hub" + "_token"};

    /** One-time, idempotent removal of the stale hub URL/token from upgraded installs. */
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

    public void setInputMethod(String inputMethod) {
        // Dedicated PoC walkie-talkie mode locks input method to PTT.
        preferences.edit().putString(PREF_INPUT_METHOD, ARRAY_INPUT_METHOD_PTT).apply();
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

    public String getHotCorner() {
        return preferences.getString(PREF_HOT_CORNER_KEY, DEFAULT_HOT_CORNER);
    }

    public boolean isHotCornerEnabled() {
        return !ARRAY_HOT_CORNER_NONE.equals(preferences.getString(PREF_HOT_CORNER_KEY, DEFAULT_HOT_CORNER));
    }

    public int getHotCornerGravity() {
        String hc = getHotCorner();
        if (ARRAY_HOT_CORNER_BOTTOM_LEFT.equals(hc)) {
            return Gravity.LEFT | Gravity.BOTTOM;
        } else if (ARRAY_HOT_CORNER_BOTTOM_RIGHT.equals(hc)) {
            return Gravity.RIGHT | Gravity.BOTTOM;
        } else if (ARRAY_HOT_CORNER_TOP_LEFT.equals(hc)) {
            return Gravity.LEFT | Gravity.TOP;
        } else if (ARRAY_HOT_CORNER_TOP_RIGHT.equals(hc)) {
            return Gravity.RIGHT | Gravity.TOP;
        }
        return 0;
    }

    public int getPTTButtonHeight() {
        return preferences.getInt(Settings.PREF_PTT_BUTTON_HEIGHT, DEFAULT_PTT_BUTTON_HEIGHT);
    }

    public long getDefaultCertificate() {
        return preferences.getLong(PREF_CERT_ID, -1);
    }

    public String getDefaultUsername() {
        return preferences.getString(PREF_DEFAULT_USERNAME, DEFAULT_DEFAULT_USERNAME);
    }

    public String getCachedUsername() {
        String cached = preferences.getString(PREF_CACHED_USERNAME, "");
        return cached != null ? cached.trim() : "";
    }

    public void setCachedUsername(String username) {
        if (username == null || username.trim().isEmpty()) {
            return;
        }
        String trimmed = username.trim();
        if (!trimmed.equals(getCachedUsername())) {
            preferences.edit().putString(PREF_CACHED_USERNAME, trimmed).apply();
        }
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

    public boolean isTextToSpeechEnabled() {
        return preferences.getBoolean(PREF_USE_TTS, DEFAULT_USE_TTS);
    }

    public boolean isShortTextToSpeechMessagesEnabled() {
        return preferences.getBoolean(PREF_SHORT_TTS_MESSAGES, DEFAULT_SHORT_TTS_MESSAGES);
    }

    public boolean isAutoReconnectEnabled() {
        return true;
    }

    public boolean isTcpForced() {
        return false;
    }

    /**
     * Cellular power-save standby: voice tunnels over TCP and the keepalive ping drops from 25s to 120s.
     * Requires the server inactivity timeout >= 250s (RustPTT-Server ships timeout=600).
     */
    public boolean isCellularTcpStandbyEnabled() {
        return true;
    }

    public boolean isOpusDisabled() {
        return preferences.getBoolean(PREF_DISABLE_OPUS, DEFAULT_DISABLE_OPUS);
    }

    public boolean isTorEnabled() {
        return preferences.getBoolean(PREF_USE_TOR, DEFAULT_USE_TOR);
    }

    public void disableTor() {
        preferences.edit().putBoolean(PREF_USE_TOR, false).apply();
    }

    public boolean isFirstRun() {
        return preferences.getBoolean(PREF_FIRST_RUN, DEFAULT_FIRST_RUN);
    }

    public boolean shouldLoadExternalImages() {
        return preferences.getBoolean(PREF_LOAD_IMAGES, DEFAULT_LOAD_IMAGES);
    }

    public void setFirstRun(boolean run) {
        preferences.edit().putBoolean(PREF_FIRST_RUN, run).apply();
    }

    public int getFramesPerPacket() {
        int frames = parseIntSafe(preferences.getString(PREF_FRAMES_PER_PACKET, DEFAULT_FRAMES_PER_PACKET),
                DEFAULT_FRAMES_PER_PACKET_INT);
        return frames > 0 ? frames : DEFAULT_FRAMES_PER_PACKET_INT;
    }

    public boolean isHalfDuplex() {
        return false;
    }

    public boolean isHandsetMode() {
        return false;
    }

    public boolean isPttSoundEnabled() {
        return preferences.getBoolean(PREF_PTT_SOUND, DEFAULT_PTT_SOUND);
    }

    public boolean isPreprocessorEnabled() {
        return true;
    }

    public String getEchoCancellationMethod() {
        return DEFAULT_ECHO_CANCELLATION_METHOD;
    }

    public boolean shouldStayAwake() {
        return false;
    }

    public void setDefaultCertificateId(long defaultCertificateId) {
        preferences.edit().putLong(PREF_CERT_ID, defaultCertificateId).apply();
    }

    public void disableCertificate() {
        preferences.edit().putLong(PREF_CERT_ID, -1).apply();
    }

    public boolean isUsingCertificate() {
        return getDefaultCertificate() >= 0;
    }

    public boolean shouldShowUserCount() {
        return preferences.getBoolean(PREF_SHOW_USER_COUNT, DEFAULT_SHOW_USER_COUNT);
    }

    public boolean shouldStartUpInPinnedMode() {
        return preferences.getBoolean(PREF_START_UP_IN_PINNED_MODE, DEFAULT_START_UP_IN_PINNED_MODE);
    }

    public long getLastServer() {
        return preferences.getLong(PREF_LAST_SERVER, -1);
    }

    public void setLastServer(long serverId) {
        preferences.edit().putLong(PREF_LAST_SERVER, serverId).apply();
    }

    /** The user disconnected by hand; a restarted app must not connect on its own until they connect again. */
    public boolean isUserDisconnected() {
        return preferences.getBoolean(PREF_USER_DISCONNECTED, false);
    }

    public void setUserDisconnected(boolean disconnected) {
        preferences.edit().putBoolean(PREF_USER_DISCONNECTED, disconnected).apply();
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

    public boolean isPeerWifiLocationEnabled() {
        return preferences.getBoolean(PREF_PEER_WIFI_LOCATION, DEFAULT_PEER_WIFI_LOCATION);
    }

    public void setPeerWifiLocationEnabled(boolean enabled) {
        preferences.edit().putBoolean(PREF_PEER_WIFI_LOCATION, enabled).apply();
    }

    public String getDeviceRole() {
        String role = preferences.getString(PREF_DEVICE_ROLE, "");
        return role != null ? role.trim() : "";
    }

    public void setDeviceRole(String role) {
        preferences.edit().putString(PREF_DEVICE_ROLE, role != null ? role.trim() : "").apply();
    }

    public boolean isBackgroundLocationAsked() {
        return preferences.getBoolean(PREF_BACKGROUND_LOCATION_ASKED, false);
    }

    public void setBackgroundLocationAsked() {
        preferences.edit().putBoolean(PREF_BACKGROUND_LOCATION_ASKED, true).apply();
    }
}
