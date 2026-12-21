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

package se.lublin.mumla.channel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.TypedArray;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentPagerAdapter;
import androidx.preference.PreferenceManager;
import androidx.viewpager.widget.PagerTabStrip;
import androidx.viewpager.widget.ViewPager;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.HumlaService;
import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.WhisperTarget;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.IHumlaObserver;
import se.lublin.humla.util.VoiceTargetMode;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.app.MumlaActivity;
import se.lublin.mumla.service.IMumlaService;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.DisplayClarityHelper;
import se.lublin.mumla.util.HumlaServiceFragment;

/**
 * Class to encapsulate both a ChannelListFragment and ChannelChatFragment.
 * Created by andrew on 02/08/13.
 */
public class ChannelFragment extends HumlaServiceFragment implements SharedPreferences.OnSharedPreferenceChangeListener, ChatTargetProvider {
    private static final String TAG = ChannelFragment.class.getName();
    private static final long PTT_FEEDBACK_TIMEOUT_MS = 2000L;

    private ViewPager mViewPager;
    private PagerTabStrip mTabStrip;
    private Button mTalkButton;
    private View mTalkView;

    private View mTargetPanel;
    private ImageView mTargetPanelCancel;
    private TextView mTargetPanelText;

    private ChatTarget mChatTarget;
    /** Chat target listeners, notified when the chat target is changed. */
    private final List<OnChatTargetSelectedListener> mChatTargetListeners = new ArrayList<>();

    /** True iff the talk button has been hidden (e.g. when muted) */
    private boolean mTalkButtonHidden;

    /** Touch PTT state & UI feedback latency/stuck-key monitoring */
    private boolean mTouchPttActive = false;
    private long mTouchPttDownElapsedMs = 0L;
    private final Handler mUiHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPttFeedbackWatchdog = () -> {
        if (mTouchPttActive && isAdded() && getContext() != null) {
            Log.w(TAG, "PTT UI feedback timeout (>2s without TALKING state)");
            TelemetryStore.getInstance(getContext()).recordEvent("UI-503", 1, 0);
        }
    };

    private final HumlaObserver mObserver = new HumlaObserver() {
        @Override
        public void onUserTalkStateUpdated(IUser user) {
            if (!isAdded() || mTalkButton == null || getService() == null || !getService().isConnected()) {
                return;
            }
            int selfSession;
            try {
                selfSession = getService().HumlaSession().getSessionId();
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "exception in onUserTalkStateUpdated: " + e);
                return;
            }
            if (user != null && user.getSession() == selfSession) {
                // Manually set button selection colour when we receive a talk state update.
                // This allows representation of talk state when using hot corners and PTT toggle.
                switch (user.getTalkState()) {
                    case TALKING:
                    case SHOUTING:
                    case WHISPERING:
                        mUiHandler.removeCallbacks(mPttFeedbackWatchdog);
                        mTalkButton.setPressed(true);
                        recordPttFeedbackLatency();
                        break;
                    case PASSIVE:
                        mUiHandler.removeCallbacks(mPttFeedbackWatchdog);
                        mTalkButton.setPressed(false);
                        break;
                }
            }
        }

        @Override
        public void onUserStateUpdated(IUser user) {
            if (!isAdded() || getService() == null || !getService().isConnected()) {
                return;
            }
            int selfSession;
            try {
                selfSession = getService().HumlaSession().getSessionId();
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "exception in onUserStateUpdated: " + e);
                return;
            }
            if (user != null && user.getSession() == selfSession) {
                configureInput();
            }
        }

        @Override
        public void onVoiceTargetChanged(VoiceTargetMode mode) {
            if (isAdded()) {
                configureTargetPanel();
            }
        }
    };

    private void recordPttFeedbackLatency() {
        long downTs = mTouchPttDownElapsedMs;
        mTouchPttDownElapsedMs = 0L;
        if (downTs <= 0L) {
            downTs = MumlaActivity.consumeLastPttKeyDownElapsedMs();
        }
        if (downTs > 0L && getContext() != null) {
            long latencyMs = Math.max(0L, SystemClock.elapsedRealtime() - downTs);
            TelemetryStore.getInstance(getContext()).recordLatencyMs("ptt_ui_feedback_ms", latencyMs);
        }
    }

    private void safeTalkKeyUp() {
        IMumlaService service = getService();
        if (service == null) {
            return;
        }
        try {
            service.onTalkKeyUp();
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            Log.d(TAG, "safeTalkKeyUp ignored while disconnected: " + e.getMessage());
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_channel, container, false);
        mViewPager = view.findViewById(R.id.channel_view_pager);
        mTabStrip = view.findViewById(R.id.channel_tab_strip);
        if (mTabStrip != null && getActivity() != null) {
            int[] attrs = new int[]{android.R.attr.colorPrimary, android.R.attr.textColorPrimaryInverse};
            TypedArray a = getActivity().obtainStyledAttributes(attrs);
            int titleStripBackground = a.getColor(0, -1);
            int titleStripColor = a.getColor(1, -1);
            a.recycle();

            mTabStrip.setTextColor(titleStripColor);
            mTabStrip.setTabIndicatorColor(titleStripColor);
            mTabStrip.setBackgroundColor(titleStripBackground);
            mTabStrip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        }

        mTalkView = view.findViewById(R.id.pushtotalk_view);
        mTalkButton = view.findViewById(R.id.pushtotalk);
        mTalkButton.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mTouchPttActive = true;
                    mTouchPttDownElapsedMs = SystemClock.elapsedRealtime();
                    mUiHandler.removeCallbacks(mPttFeedbackWatchdog);
                    mUiHandler.postDelayed(mPttFeedbackWatchdog, PTT_FEEDBACK_TIMEOUT_MS);
                    if (getService() != null) {
                        try {
                            getService().onTalkKeyDown();
                        } catch (HumlaDisconnectedException | IllegalStateException e) {
                            Log.d(TAG, "onTalkKeyDown ignored while disconnected: " + e.getMessage());
                        }
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    if (mTouchPttActive && getContext() != null) {
                        Log.w(TAG, "Touch PTT received ACTION_CANCEL; releasing talk key to prevent hot-mic");
                        TelemetryStore.getInstance(getContext()).recordEvent("UI-503", 2, 0);
                    }
                    // Fall through to release talk key
                case MotionEvent.ACTION_UP:
                    mTouchPttActive = false;
                    mTouchPttDownElapsedMs = 0L;
                    mUiHandler.removeCallbacks(mPttFeedbackWatchdog);
                    if (mTalkButton != null) {
                        mTalkButton.setPressed(false);
                    }
                    safeTalkKeyUp();
                    break;
            }
            return true;
        });
        mTargetPanel = view.findViewById(R.id.target_panel);
        mTargetPanelCancel = view.findViewById(R.id.target_panel_cancel);
        mTargetPanelCancel.setOnClickListener(v -> {
            if (getService() == null || !getService().isConnected()) {
                return;
            }
            try {
                IHumlaSession session = getService().HumlaSession();
                if (session.getVoiceTargetMode() == VoiceTargetMode.WHISPER) {
                    byte target = session.getVoiceTargetId();
                    session.setVoiceTargetId((byte) 0);
                    session.unregisterWhisperTarget(target);
                }
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "target cancel ignored while disconnected: " + e.getMessage());
            }
        });
        mTargetPanelText = view.findViewById(R.id.target_panel_warning);
        configureInput();
        return view;
    }

    @Override
    public void onActivityCreated(Bundle savedInstanceState) {
        super.onActivityCreated(savedInstanceState);

        if (getActivity() != null) {
            SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(getActivity());
            preferences.registerOnSharedPreferenceChangeListener(this);
        }

        if (mViewPager != null) {
            ChannelFragmentPagerAdapter pagerAdapter = new ChannelFragmentPagerAdapter(getChildFragmentManager());
            mViewPager.setAdapter(pagerAdapter);
        }
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater inflater) {
        super.onCreateOptionsMenu(menu, inflater);
        inflater.inflate(R.menu.channel_menu, menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        Context ctx = getContext();
        if (ctx == null) {
            return super.onOptionsItemSelected(item);
        }
        Settings settings = Settings.getInstance(ctx);
        int itemId = item.getItemId();
        if (itemId == R.id.menu_input_voice) {
            settings.setInputMethod(Settings.ARRAY_INPUT_METHOD_VOICE);
            return true;
        } else if (itemId == R.id.menu_input_ptt) {
            settings.setInputMethod(Settings.ARRAY_INPUT_METHOD_PTT);
            return true;
        } else if (itemId == R.id.menu_input_continuous) {
            settings.setInputMethod(Settings.ARRAY_INPUT_METHOD_CONTINUOUS);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onPause() {
        super.onPause();
        mUiHandler.removeCallbacks(mPttFeedbackWatchdog);
        Context ctx = getContext();
        boolean wasTouchPtt = mTouchPttActive;
        mTouchPttActive = false;
        mTouchPttDownElapsedMs = 0L;
        if (mTalkButton != null) {
            mTalkButton.setPressed(false);
        }
        if (ctx != null && (wasTouchPtt || !Settings.getInstance(ctx).isPushToTalkToggle())) {
            // Release talk key via IMumlaService so TOT timers, release tones, and battery hooks stay consistent.
            safeTalkKeyUp();
        }
    }

    @Override
    public void onDestroy() {
        mUiHandler.removeCallbacksAndMessages(null);
        Context ctx = getContext();
        if (ctx != null) {
            SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(ctx);
            preferences.unregisterOnSharedPreferenceChangeListener(this);
        }
        super.onDestroy();
    }

    @Override
    public IHumlaObserver getServiceObserver() {
        return mObserver;
    }

    @Override
    public void onServiceBound(IHumlaService service) {
        super.onServiceBound(service);
        if (isAdded() && service != null && service.getConnectionState() == HumlaService.ConnectionState.CONNECTED) {
            configureTargetPanel();
            configureInput();
        }
    }

    private void configureTargetPanel() {
        if (!isAdded() || mTargetPanel == null || mTargetPanelText == null
                || getService() == null || !getService().isConnected()) {
            return;
        }
        try {
            IHumlaSession session = getService().HumlaSession();
            VoiceTargetMode mode = session.getVoiceTargetMode();
            if (mode == VoiceTargetMode.WHISPER) {
                WhisperTarget target = session.getWhisperTarget();
                if (target != null) {
                    mTargetPanel.setVisibility(View.VISIBLE);
                    mTargetPanelText.setText(getString(R.string.shout_target, target.getName()));
                    return;
                }
            }
            mTargetPanel.setVisibility(View.GONE);
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            Log.d(TAG, "exception in configureTargetPanel: " + e);
        }
    }

    /**
     * Configures the fragment in accordance with the user's interface preferences.
     */
    private void configureInput() {
        Context ctx = getContext();
        if (!isAdded() || ctx == null || mTalkButton == null || mTalkView == null) {
            return;
        }
        Settings settings = Settings.getInstance(ctx);
        DisplayMetrics dm = getResources().getDisplayMetrics();

        // Preference stores dp (default 150 dp); convert accurately to px before clamping.
        int pttHeightDp = settings.getPTTButtonHeight();
        int pttHeightPx = Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, pttHeightDp, dm));
        int screenHeightPx = dm.heightPixels;

        if (DisplayClarityHelper.isClarityModeEnabled(ctx)) {
            int maxCompactPttPx = Math.max(24, Math.min(36, (int) (screenHeightPx * 0.16f)));
            pttHeightPx = Math.min(pttHeightPx, maxCompactPttPx);
            mTalkButton.setMinHeight(0);
            mTalkButton.setMinimumHeight(0);
            mTalkButton.setPadding(4, 0, 4, 0);
        } else {
            int maxScreenPttPx = Math.max(48, (int) (screenHeightPx * 0.35f));
            pttHeightPx = Math.min(pttHeightPx, maxScreenPttPx);
        }

        ViewGroup.LayoutParams params = mTalkButton.getLayoutParams();
        params.height = pttHeightPx;
        mTalkButton.setLayoutParams(params);

        boolean muted = false;
        if (getService() != null && getService().isConnected()) {
            IUser self = null;
            try {
                self = getService().HumlaSession().getSessionUser();
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "exception in configureInput: " + e);
            }
            muted = self == null || self.isMuted() || self.isSuppressed() || self.isSelfMuted();
        }
        boolean showPttButton =
                !muted &&
                settings.isPushToTalkButtonShown() &&
                settings.getInputMethod().equals(Settings.ARRAY_INPUT_METHOD_PTT);
        setTalkButtonHidden(!showPttButton);
    }

    private void setTalkButtonHidden(final boolean hidden) {
        if (mTalkView != null) {
            mTalkView.setVisibility(hidden ? View.GONE : View.VISIBLE);
        }
        mTalkButtonHidden = hidden;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (!isAdded()) {
            return;
        }
        if (Settings.PREF_INPUT_METHOD.equals(key)
                || Settings.PREF_PUSH_BUTTON_HIDE_KEY.equals(key)
                || Settings.PREF_PTT_BUTTON_HEIGHT.equals(key)) {
            configureInput();
        }
    }

    @Override
    public ChatTarget getChatTarget() {
        return mChatTarget;
    }

    @Override
    public void setChatTarget(ChatTarget target) {
        mChatTarget = target;
        for (OnChatTargetSelectedListener listener : mChatTargetListeners) {
            listener.onChatTargetSelected(target);
        }
    }

    @Override
    public void registerChatTargetListener(OnChatTargetSelectedListener listener) {
        mChatTargetListeners.add(listener);
    }

    @Override
    public void unregisterChatTargetListener(OnChatTargetSelectedListener listener) {
        mChatTargetListeners.remove(listener);
    }

    private class ChannelFragmentPagerAdapter extends FragmentPagerAdapter {

        public ChannelFragmentPagerAdapter(FragmentManager fm) {
            super(fm, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT);
        }

        @Override
        public Fragment getItem(int i) {
            Fragment fragment = null;
            Bundle args = new Bundle();
            switch (i) {
                case 0:
                    fragment = new ChannelListFragment();
                    break;
                case 1:
                    fragment = new ChannelChatFragment();
                    break;
            }
            fragment.setArguments(args);
            return fragment;
        }

        @Override
        public CharSequence getPageTitle(int position) {
            switch (position) {
                case 0:
                    return getString(R.string.channel).toUpperCase();
                case 1:
                    return getString(R.string.chat).toUpperCase();
                default:
                    return null;
            }
        }

        @Override
        public int getCount() {
            return 2;
        }
    }
}
