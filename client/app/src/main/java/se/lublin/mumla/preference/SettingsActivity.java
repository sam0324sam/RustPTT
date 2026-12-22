package se.lublin.mumla.preference;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.widget.Toolbar;
import androidx.fragment.app.Fragment;
import androidx.preference.Preference;

import se.lublin.mumla.R;
import se.lublin.mumla.app.BaseClarityActivity;
import se.lublin.mumla.app.DrawerAdapter;
import se.lublin.mumla.app.MumlaActivity;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.DisplayClarityHelper;
import se.lublin.mumla.telemetry.TelemetryCodes;

public class SettingsActivity extends BaseClarityActivity {
    private static final String TAG = SettingsActivity.class.getName();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        Toolbar toolbar = findViewById(R.id.toolbar);
        DisplayClarityHelper.applyCompactToolbar(this, toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle(R.string.action_settings);
        }

        toolbar.setNavigationOnClickListener(v -> getOnBackPressedDispatcher().onBackPressed());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (!getSupportFragmentManager().popBackStackImmediate()) {
                    // Finish activity if nothing was popped from stack
                    finish();
                }
            }
        });

        if (savedInstanceState == null) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.settings_container, new RootPreferenceFragment())
                    .commit();
        }

        getSupportFragmentManager().setFragmentResultListener("launchFragment", this, (requestKey, result) -> {
            String fragmentClassName = result.getString("fragmentClassName");
            if (fragmentClassName != null && !getSupportFragmentManager().isStateSaved()) {
                try {
                    Fragment fragment = getSupportFragmentManager()
                            .getFragmentFactory()
                            .instantiate(getClassLoader(), fragmentClassName);
                    // Pass it on to the fragment so its onResume can set the title, see MumlaPreferenceFragment
                    fragment.setArguments(result);
                    getSupportFragmentManager()
                            .beginTransaction()
                            .replace(R.id.settings_container, fragment)
                            .addToBackStack(null)
                            .commit();
                } catch (Exception e) {
                    Log.w(TAG, "Failed to launch settings fragment: " + fragmentClassName, e);
                    TelemetryStore.getInstance(this).recordEvent(TelemetryCodes.UI_ACTION_FAILED, 10, 0);
                }
            }
        });
    }

    public static class RootPreferenceFragment extends MumlaPreferenceFragment {
        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.preference_headers, rootKey);
            Preference serverInfoPref = findPreference("server_info");
            if (serverInfoPref != null) {
                serverInfoPref.setOnPreferenceClickListener(preference -> {
                    Intent intent = new Intent(requireContext(), MumlaActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    intent.putExtra(MumlaActivity.EXTRA_DRAWER_FRAGMENT, DrawerAdapter.ITEM_INFO);
                    startActivity(intent);
                    requireActivity().finish();
                    return true;
                });
            }
        }
    }
}
