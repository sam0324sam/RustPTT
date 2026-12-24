package se.lublin.mumla.app;

import static androidx.appcompat.app.AppCompatDelegate.setApplicationLocales;
import static androidx.core.os.LocaleListCompat.forLanguageTags;
import static androidx.core.os.LocaleListCompat.getEmptyLocaleList;
import static se.lublin.mumla.Settings.PREF_LANGUAGE;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.preference.PreferenceManager;

import se.lublin.mumla.logging.CrashLogHandler;
import se.lublin.mumla.service.PocketLockState;
import se.lublin.mumla.service.TheaterSetting;

public class MumlaApplication extends Application implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static volatile long sAppCreateElapsedMs = 0L;

    public static long getAppCreateElapsedMs() {
        return sAppCreateElapsedMs;
    }

    @Override
    public void onCreate() {
        sAppCreateElapsedMs = SystemClock.elapsedRealtime();
        super.onCreate();
        CrashLogHandler.install(this);
        TheaterSetting.clear(this); // first: a crash under the pocket lock leaves the keys dead
        // The service asks for the lock screen through PocketLockState, so it never names the Activity.
        PocketLockState.setLauncher(PocketLockActivity::show);
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        applyTheme(preferences);
        applyLanguage(preferences);
        preferences.registerOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences preferences, @Nullable String key) {
        if (key == null) {
            return;
        }
        if (PREF_LANGUAGE.equals(key)) {
            applyLanguage(preferences);
        }
    }

    private static void applyLanguage(SharedPreferences preferences) {
        String language = preferences.getString(PREF_LANGUAGE, "zh-TW");
        if (language == null || language.equals("system")) {
            setApplicationLocales(getEmptyLocaleList());
        } else {
            // Migrate legacy zh-CN selection (stripped by resourceConfigurations) to zh-TW
            if (language.equals("zh-CN")) {
                language = "zh-TW";
                preferences.edit().putString(PREF_LANGUAGE, language).apply();
            }
            setApplicationLocales(forLanguageTags(language));
        }
    }

    private static void applyTheme(SharedPreferences preferences) {
        // Dedicated PoC walkie-talkie build locks dark mode for OLED/low-power clarity.
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
    }
}
