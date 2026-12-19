package se.lublin.mumla.preference;

import android.content.Context;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.preference.Preference;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Locale;

import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.R;
import se.lublin.mumla.app.UiBackgroundExecutor;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.util.ServerConfigFileManager;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.service.TimezoneGuardianManager;
import se.lublin.mumla.update.OtaClient;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.util.AppUpdaterManager;
import se.lublin.mumla.util.RemoteLogUploader;

public class GeneralSettingsFragment extends MumlaPreferenceFragment {
    private Preference mCheckUpdatePref;
    private final AppUpdaterManager.UpdateListener mUpdateListener = new AppUpdaterManager.UpdateListener() {
        @Override
        public void onStateChanged(@NonNull AppUpdaterManager.State state, @NonNull String statusMessage) {
            if (!isAdded() || mCheckUpdatePref == null) {
                return;
            }
            if (state == AppUpdaterManager.State.IDLE || statusMessage.isEmpty()) {
                mCheckUpdatePref.setSummary(getDefaultUpdateSummary());
            } else {
                mCheckUpdatePref.setSummary(statusMessage);
            }
        }

        @Override
        public void onUpdateOffered(@NonNull OtaClient.Info info) {
            if (isAdded()) {
                askToDownload(info);
            }
        }
    };

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.settings_general, rootKey);

        Preference uploadLogPref = findPreference("action_upload_debug_log");
        if (uploadLogPref != null) {
            uploadLogPref.setOnPreferenceClickListener(preference -> {
                MumlaService service = MumlaService.getInstance();
                if (service == null || !service.isConnected()) {
                    Toast.makeText(requireContext(), "請先連線", Toast.LENGTH_SHORT).show();
                    return true;
                }
                Toast.makeText(requireContext(), R.string.pref_uploading_log, Toast.LENGTH_SHORT).show();
                final Context appCtx = requireContext().getApplicationContext();
                service.uploadDebugLog(RemoteLogUploader.REASON_MANUAL, error ->
                        AppExecutors.mainHandler().post(() -> Toast.makeText(appCtx,
                                error == null ? "除錯日誌已上傳" : "上傳失敗: " + error,
                                Toast.LENGTH_LONG).show()));
                return true;
            });
        }

        mCheckUpdatePref = findPreference("action_check_update_now");
        if (mCheckUpdatePref != null) {
            mCheckUpdatePref.setSummary(getDefaultUpdateSummary());
            mCheckUpdatePref.setOnPreferenceClickListener(preference -> {
                MumlaService service = MumlaService.getInstance();
                if (service == null || !service.isInChannel()) {
                    Toast.makeText(requireContext(), "請先進入頻道", Toast.LENGTH_SHORT).show();
                    return true;
                }
                AppUpdaterManager.checkForUpdate(requireContext());
                return true;
            });
        }

        Preference reloadConfigPref = findPreference("action_reload_server_config");
        if (reloadConfigPref != null) {
            reloadConfigPref.setOnPreferenceClickListener(preference -> {
                reloadServerConfig();
                return true;
            });
        }

        Preference autoTzPref = findPreference(se.lublin.mumla.Settings.PREF_AUTO_TIMEZONE);
        if (autoTzPref != null) {
            autoTzPref.setOnPreferenceChangeListener((preference, newValue) -> {
                TimezoneGuardianManager.getInstance(requireContext()).triggerSyncDelayed(300);
                return true;
            });
        }

        Preference manualTzPref = findPreference(se.lublin.mumla.Settings.PREF_MANUAL_TIMEZONE);
        if (manualTzPref != null) {
            manualTzPref.setOnPreferenceChangeListener((preference, newValue) -> {
                TimezoneGuardianManager.getInstance(requireContext()).triggerSyncDelayed(300);
                return true;
            });
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        AppUpdaterManager.addListener(mUpdateListener);
    }

    @Override
    public void onStop() {
        AppUpdaterManager.removeListener(mUpdateListener);
        super.onStop();
    }

    @Override
    public void onDestroyView() {
        mCheckUpdatePref = null;
        super.onDestroyView();
    }

    private void reloadServerConfig() {
        final Context appContext = requireContext().getApplicationContext();
        UiBackgroundExecutor.execute(() -> {
            ServerConfigFileManager.SyncReport report;
            try {
                report = ServerConfigFileManager.syncFromConfigFile(appContext,
                        MumlaSQLiteDatabase.getInstance(appContext),
                        se.lublin.mumla.Settings.getInstance(appContext));
            } catch (Exception e) {
                report = null;
            }
            final ServerConfigFileManager.SyncReport result = report;
            UiBackgroundExecutor.postMain(() -> {
                if (!isAdded()) {
                    return;
                }
                String message;
                if (result == null || result.status() == ServerConfigFileManager.SyncReport.Status.ERROR) {
                    message = getString(R.string.reload_server_config_error);
                } else if (result.status() == ServerConfigFileManager.SyncReport.Status.NO_FILE) {
                    message = getString(R.string.reload_server_config_no_file);
                } else if (result.status() == ServerConfigFileManager.SyncReport.Status.EMPTY) {
                    message = getString(R.string.reload_server_config_empty);
                } else {
                    message = getString(R.string.reload_server_config_result,
                            result.inserted(), result.updated(), result.deleted());
                }
                Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show();
            });
        });
    }

    private void askToDownload(@NonNull OtaClient.Info info) {
        String message = String.format(Locale.US, "新版本：%s\n大小：%.1f MB\n\n是否下載？",
                info.versionName(), info.size() / (1024.0 * 1024.0));
        Context appContext = requireContext().getApplicationContext();
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("發現新版本")
                .setMessage(message)
                .setPositiveButton("下載", (dialog, which) ->
                        AppUpdaterManager.download(appContext, info))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String getDefaultUpdateSummary() {
        return getString(R.string.pref_check_update_now_sum) + " (" + BuildConfig.GIT_SHA + ")";
    }
}
