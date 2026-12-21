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

import static android.content.Context.RECEIVER_NOT_EXPORTED;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.view.ActionMode;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.util.HumlaException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.IHumlaObserver;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.DatabaseProvider;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.HumlaServiceFragment;
import se.lublin.mumla.service.SessionGateway;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.humla.model.Server;
import se.lublin.mumla.db.UserPrefsStore;
import se.lublin.mumla.util.AppExecutors;

public class ChannelListFragment extends HumlaServiceFragment implements OnChannelClickListener, OnUserClickListener,
        ChannelListCallbacks, SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String TAG = ChannelListFragment.class.getName();

    private static volatile int sPendingChannelJoinId = -1;
    private static volatile long sPendingChannelJoinElapsedMs = 0L;

    public static void markChannelJoinRequested(int channelId) {
        sPendingChannelJoinId = channelId;
        sPendingChannelJoinElapsedMs = SystemClock.elapsedRealtime();
    }

    /** Join button and channel menu: remember the request, then ask the server. */
    static boolean requestJoin(IHumlaService service, int channelId) {
        if (!SessionGateway.of(service).isConnected()) {
            return false;
        }
        markChannelJoinRequested(channelId);
        return SessionGateway.of(service).join(channelId);
    }

    private final IHumlaObserver mServiceObserver = new HumlaObserver() {
        @Override
        public void onDisconnected(HumlaException e) {
            if (mChannelView != null) {
                mChannelView.setAdapter(null);
            }
        }

        @Override
        public void onUserJoinedChannel(IUser user, IChannel newChannel, IChannel oldChannel) {
            if (!isAdded() || mChannelListAdapter == null) {
                return;
            }
            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();

            if (user == null || newChannel == null) {
                return;
            }

            int selfSession = SessionGateway.of(getService()).selfSessionId();
            if (selfSession == -1) {
                return;
            }

            if (user.getSession() == selfSession) {
                scrollToChannel(newChannel.getId());
                if (sPendingChannelJoinId == newChannel.getId() && sPendingChannelJoinElapsedMs > 0L) {
                    long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - sPendingChannelJoinElapsedMs);
                    sPendingChannelJoinId = -1;
                    sPendingChannelJoinElapsedMs = 0L;
                    Context ctx = getContext();
                    if (ctx != null) {
                        TelemetryStore.getInstance(ctx).recordLatencyMs(TelemetryCodes.CHANNEL_SWITCH_MS, elapsed);
                    }
                }
            }
        }

        @Override
        public void onChannelAdded(IChannel channel) {
            if (!isAdded() || mChannelListAdapter == null) {
                return;
            }
            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();
        }

        @Override
        public void onChannelRemoved(IChannel channel) {
            if (!isAdded() || mChannelListAdapter == null) {
                return;
            }
            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();
        }

        @Override
        public void onChannelStateUpdated(IChannel channel) {
            if (!isAdded() || mChannelListAdapter == null) {
                return;
            }
            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();
        }

        @Override
        public void onUserConnected(IUser user) {
            if (!isAdded() || mChannelListAdapter == null) {
                return;
            }
            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();
        }

        @Override
        public void onUserRemoved(IUser user, String reason) {
            // If we are the user being removed, don't update the channel list.
            // We won't be in a synchronized state.
            if (!isAdded() || mChannelListAdapter == null || getService() == null || !getService().isConnected()) {
                return;
            }

            mChannelListAdapter.updateChannels();
            mChannelListAdapter.notifyDataSetChanged();
        }

        @Override
        public void onUserStateUpdated(IUser user) {
            if (!isAdded() || mChannelListAdapter == null || mChannelView == null || user == null) {
                return;
            }
            mChannelListAdapter.updateUserStates(user, mChannelView);
            if (getActivity() != null) {
                getActivity().supportInvalidateOptionsMenu(); // Update self mute/deafen state
            }
        }

        @Override
        public void onUserTalkStateUpdated(IUser user) {
            if (!isAdded() || mChannelListAdapter == null || mChannelView == null || user == null) {
                return;
            }
            mChannelListAdapter.updateUserStates(user, mChannelView);
        }
    };

    private final BroadcastReceiver mBluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (isAdded() && getActivity() != null) {
                getActivity().supportInvalidateOptionsMenu(); // Update bluetooth menu item
            }
        }
    };

    private Context mAppContext;
    private boolean mBluetoothReceiverRegistered = false;
    private RecyclerView mChannelView;
    private ChannelListAdapter mChannelListAdapter;
    private ChatTargetProvider mTargetProvider;
    private DatabaseProvider mDatabaseProvider;
    private ActionMode mActionMode;
    private Settings mSettings;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
    }

    @Override
    public void onAttach(Activity activity) {
        super.onAttach(activity);
        mAppContext = activity.getApplicationContext();
        try {
            mTargetProvider = (ChatTargetProvider) getParentFragment();
        } catch (ClassCastException e) {
            throw new ClassCastException(getParentFragment().toString() + " must implement ChatTargetProvider");
        }
        try {
            mDatabaseProvider = (DatabaseProvider) getActivity();
        } catch (ClassCastException e) {
            throw new ClassCastException(getActivity().toString() + " must implement DatabaseProvider");
        }
        mSettings = Settings.getInstance(activity);
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(mAppContext);
        preferences.registerOnSharedPreferenceChangeListener(this);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container,
                             Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_channel_list, container, false);
        mChannelView = view.findViewById(R.id.channelUsers);
        mChannelView.setLayoutManager(new LinearLayoutManager(getActivity()));
        return view;
    }

    @Override
    public void onActivityCreated(Bundle savedInstanceState) {
        super.onActivityCreated(savedInstanceState);
        if (mChannelView != null) {
            registerForContextMenu(mChannelView);
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        Activity activity = getActivity();
        if (activity != null && !mBluetoothReceiverRegistered) {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activity.registerReceiver(mBluetoothReceiver, filter, RECEIVER_NOT_EXPORTED);
            } else {
                activity.registerReceiver(mBluetoothReceiver, filter);
            }
            mBluetoothReceiverRegistered = true;
        }
    }

    @Override
    public void onStop() {
        Activity activity = getActivity();
        if (activity != null && mBluetoothReceiverRegistered) {
            try {
                activity.unregisterReceiver(mBluetoothReceiver);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Bluetooth receiver already unregistered: " + e.getMessage());
            }
            mBluetoothReceiverRegistered = false;
        }
        super.onStop();
    }

    @Override
    public void onDestroy() {
        if (mAppContext != null) {
            SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(mAppContext);
            preferences.unregisterOnSharedPreferenceChangeListener(this);
        }
        super.onDestroy();
    }

    @Override
    public IHumlaObserver getServiceObserver() {
        return mServiceObserver;
    }

    @Override
    public void onServiceBound(IHumlaService service) {
        if (!isAdded() || getActivity() == null) {
            return;
        }
        if (mChannelListAdapter == null) {
            setupChannelList();
        } else {
            mChannelListAdapter.setService(service);
        }
    }

    @Override
    public void onPrepareOptionsMenu(Menu menu) {
        super.onPrepareOptionsMenu(menu);
        if (!isAdded() || getActivity() == null) {
            return;
        }

        // No mute or deafen buttons: a radio never needs them, and a stray key press silenced PTT.
        MenuItem bluetoothItem = menu.findItem(R.id.menu_bluetooth);
        if (bluetoothItem != null) {
            SessionGateway.of(getService()).run(
                    session -> bluetoothItem.setChecked(session.usingBluetoothSco()));
        }
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater inflater) {
        inflater.inflate(R.menu.fragment_channel_list, menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == R.id.menu_bluetooth) {
            SessionGateway gateway = SessionGateway.of(getService());
            if (gateway.isConnected()) {
                item.setChecked(!item.isChecked());
                boolean on = item.isChecked();
                if (gateway.run(session -> {
                    if (on) {
                        session.enableBluetoothSco();
                    } else {
                        session.disableBluetoothSco();
                    }
                })) {
                    return true;
                }
            }
        }
        return super.onOptionsItemSelected(item);
    }

    private void setupChannelList() {
        if (getActivity() == null || mDatabaseProvider == null || mChannelView == null) {
            return;
        }
        mChannelListAdapter = new ChannelListAdapter(getActivity(), getService(), this,
                mSettings.shouldShowUserCount());
        mChannelListAdapter.setOnChannelClickListener(this);
        mChannelListAdapter.setOnUserClickListener(this);
        mChannelView.setAdapter(mChannelListAdapter);
        mChannelListAdapter.notifyDataSetChanged();
    }

    @Override
    public void onJoin(IChannel channel) {
        requestJoin(getService(), channel.getId());
    }

    @Override
    public void onChannelMore(View anchor, IChannel channel) {
        new ChannelMenu(getActivity(), channel, getService()).showPopup(anchor);
    }

    @Override
    public void onUserMore(View anchor, IUser user) {
        IHumlaService service = getService();
        if (service != null) {
            new UserMenu(getActivity(), user, service, this::onLocalStateChanged).showPopup(anchor);
        }
    }

    @Override
    public void onLocalStateChanged(final IUser user) {
        if (mChannelListAdapter != null) {
            mChannelListAdapter.notifyDataSetChanged();
        }
        IHumlaService service = getService();
        if (service == null || user == null || mDatabaseProvider == null) {
            return;
        }
        final Server server = service.getTargetServer();
        if (server == null || !LocalUserStateSaver.shouldSave(server.isSaved(), user.getUserId())) {
            return;
        }
        final UserPrefsStore userPrefs = mDatabaseProvider.getDatabase();
        final long serverId = server.getId();
        final int userId = user.getUserId();
        final boolean localMuted = user.isLocalMuted();
        final boolean localIgnored = user.isLocalIgnored();
        AppExecutors.io().execute(() -> {
            try {
                LocalUserStateSaver.save(userPrefs, serverId, userId, localMuted, localIgnored);
            } catch (Exception e) {
                Log.w(TAG, "Failed to persist local mute/ignore state", e);
            }
        });
    }

    /**
     * Scrolls to the passed channel.
     */
    public void scrollToChannel(int channelId) {
        if (mChannelListAdapter == null || mChannelView == null) {
            return;
        }
        int channelPosition = mChannelListAdapter.getChannelPosition(channelId);
        if (channelPosition >= 0) {
            mChannelView.scrollToPosition(channelPosition);
        }
    }

    /**
     * Scrolls to the passed user.
     */
    public void scrollToUser(int userId) {
        if (mChannelListAdapter == null || mChannelView == null) {
            return;
        }
        int userPosition = mChannelListAdapter.getUserPosition(userId);
        if (userPosition >= 0) {
            mChannelView.scrollToPosition(userPosition);
        }
    }

    @Override
    public void onChannelClick(IChannel channel) {
        if (!isAdded() || getActivity() == null || mTargetProvider == null) {
            return;
        }
        if (mTargetProvider.getChatTarget() != null &&
                channel.equals(mTargetProvider.getChatTarget().getChannel()) &&
                mActionMode != null) {
            mActionMode.finish();
        } else {
            ActionMode.Callback cb = new ChatTargetActionModeCallback(mTargetProvider, new ChatTargetProvider.ChatTarget(channel)) {
                @Override
                public void onDestroyActionMode(ActionMode actionMode) {
                    super.onDestroyActionMode(actionMode);
                    mActionMode = null;
                }
            };
            mActionMode = ((AppCompatActivity) getActivity()).startSupportActionMode(cb);
        }
    }

    @Override
    public void onUserClick(IUser user) {
        if (!isAdded() || getActivity() == null || mTargetProvider == null) {
            return;
        }
        if (mTargetProvider.getChatTarget() != null &&
                user.equals(mTargetProvider.getChatTarget().getUser()) &&
                mActionMode != null) {
            mActionMode.finish();
        } else {
            ActionMode.Callback cb = new ChatTargetActionModeCallback(mTargetProvider, new ChatTargetProvider.ChatTarget(user)) {
                @Override
                public void onDestroyActionMode(ActionMode actionMode) {
                    super.onDestroyActionMode(actionMode);
                    mActionMode = null;
                }
            };
            mActionMode = ((AppCompatActivity) getActivity()).startSupportActionMode(cb);
        }
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (isAdded() && Settings.PREF_SHOW_USER_COUNT.equals(key) && mChannelListAdapter != null) {
            mChannelListAdapter.setShowChannelUserCount(mSettings.shouldShowUserCount());
        }
    }
}
