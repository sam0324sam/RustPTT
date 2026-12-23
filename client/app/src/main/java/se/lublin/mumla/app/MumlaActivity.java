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

package se.lublin.mumla.app;

import android.Manifest;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.ActionBarDrawerToggle;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.Toolbar;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.jetbrains.annotations.NotNull;

import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.Server;
import se.lublin.humla.util.HumlaException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.MumbleURLParser;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.DatabaseProvider;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.map.MapFragment;
import se.lublin.mumla.servers.ServerListFragment;
import se.lublin.mumla.servers.ServerEditFragment;
import se.lublin.mumla.service.DeviceRole;
import se.lublin.mumla.service.IMumlaService;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.update.AppUpdaterManager;
import se.lublin.mumla.util.DisplayClarityHelper;
import se.lublin.mumla.util.HumlaServiceFragment;
import se.lublin.mumla.util.HumlaServiceProvider;
import se.lublin.mumla.location.LocationPermissions;
import se.lublin.mumla.service.DisconnectInfo;
import se.lublin.mumla.util.ServerConfigSync;
import se.lublin.mumla.RuntimeState;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.db.ServerStore;
import se.lublin.mumla.service.SessionGateway;

public class MumlaActivity extends BaseClarityActivity implements ListView.OnItemClickListener,
        ServerListFragment.ServerConnectHandler, HumlaServiceProvider, DatabaseProvider,
        DrawerAdapter.DrawerDataProvider, ServerEditFragment.ServerEditListener {
    private static final String TAG = MumlaActivity.class.getName();

    /**
     * If specified, the provided integer drawer fragment ID is shown when the activity is created.
     */
    public static final String EXTRA_DRAWER_FRAGMENT = "drawer_fragment";

    private static final String STATE_PENDING_SERVER = "state_pending_server";
    private static final String STATE_PERM_NOTIF_ASKED = "state_perm_notif_asked";
    private static final String STATE_PERM_LOC_ASKED = "state_perm_loc_asked";
    private static final String STATE_AUTO_CONNECT_ATTEMPTED = "state_auto_connect_attempted";
    private static final String STATE_USER_MANUALLY_DISCONNECTED = "state_user_manually_disconnected";

    private static final AtomicBoolean sColdStartRecorded = new AtomicBoolean(false);

    /** See {@link HardwareKeyRouter#consumeLastPttKeyDownElapsedMs()}. */
    public static long consumeLastPttKeyDownElapsedMs() {
        return HardwareKeyRouter.consumeLastPttKeyDownElapsedMs();
    }

    private IMumlaService mService;
    private boolean mServiceBound = false;
    private MumlaDatabase mDatabase;
    private Settings mSettings;
    private RuntimeState mRuntimeState;

    private ActionBarDrawerToggle mDrawerToggle;
    private DrawerLayout mDrawerLayout;
    private ListView mDrawerList;
    private ViewGroup mMainContentContainer;
    private DrawerAdapter mDrawerAdapter;

    private static final int PERMISSIONS_REQUEST_RECORD_AUDIO = 1;
    private static final int PERMISSIONS_REQUEST_POST_NOTIFICATIONS = 2;
    private static final int PERMISSIONS_REQUEST_LOCATION = 3;
    private static final int PERMISSIONS_REQUEST_BACKGROUND_LOCATION = 4;
    private Server mServerPendingPerm = null;
    private Server mPendingReconnectServer = null;
    private final DrawerNavigator mDrawerNavigator = new DrawerNavigator(this, R.id.content_frame,
            new DrawerNavigator.Host() {
                @Override
                public boolean isConnected() {
                    return mService != null && mService.isConnected();
                }

                @Override
                public boolean isPhone() {
                    return DeviceRole.current(MumlaActivity.this) == DeviceRole.PHONE;
                }

                @Nullable
                @Override
                public String drawerTitle(int id) {
                    DrawerAdapter.DrawerRow row = mDrawerAdapter != null ? mDrawerAdapter.getItemWithId(id) : null;
                    return row != null ? row.title : null;
                }
            });
    private final HardwareKeyRouter mKeyRouter = new HardwareKeyRouter(new HardwareKeyRouter.Host() {
        @Override
        public void notifyUserActivity() {
            if (mService != null) {
                mService.notifyUserActivity();
            }
        }

        @Override
        public boolean isPocketLockedOrRecentlyUnlocked() {
            return PocketLockActivity.isLockedOrRecentlyUnlocked();
        }

        @Override
        public boolean isDrawerOpen() {
            return mDrawerLayout != null && mDrawerLayout.isDrawerOpen(GravityCompat.START);
        }

        @Override
        public void closeDrawer() {
            mDrawerLayout.closeDrawer(GravityCompat.START);
        }

        @Override
        public boolean drawerListHasFocus() {
            return mDrawerList == null || mDrawerList.hasFocus();
        }

        @Override
        public void focusFirstDrawerItem() {
            MumlaActivity.this.focusFirstDrawerItem();
        }

        @Override
        public boolean isFocusStuck() {
            View focused = getCurrentFocus();
            return focused == null || focused == mDrawerLayout;
        }

        @Override
        public boolean recoverPageFocus() {
            return MumlaActivity.this.recoverPageFocus();
        }

        @Override
        public Integer pttKeyCode() {
            return mSettings != null ? mSettings.getPushToTalkKey() : null;
        }

        @Override
        public boolean canTalk() {
            return mService != null;
        }

        @Override
        public void onTalkKeyDown() {
            mService.onTalkKeyDown();
        }

        @Override
        public void onTalkKeyUp() {
            mService.onTalkKeyUp();
        }
    });
    private boolean mPermPostNotificationsAsked = false;
    private boolean mPermLocationAsked = false;

    private boolean mAutoConnectAttempted = false;
    /** A manual disconnect in this activity; only this, not the persisted flag, stops its start-up connect. */
    private boolean mUserManuallyDisconnected = false;
    /** The permission requests were started for the start-up connect: the service connects at the end. */
    private boolean mStartupConnectPending = false;

    private AlertDialog mConnectingDialog;
    private AlertDialog mErrorDialog;
    /** "Really cancel?"; unlike the other two it stays open while retries come and go. */
    private AlertDialog mCancelReconnectDialog;
    private AlertDialog mPermissionDeniedDialog;
    private AlertDialog mDisconnectDialog;
    private AlertDialog mReconnectDialog;

    /**
     * List of fragments to be notified about service state changes.
     */
    private final List<HumlaServiceFragment> mServiceFragments = new ArrayList<>();

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (!mServiceBound || isFinishing() || isDestroyed()) {
                return;
            }
            mService = ((MumlaService.MumlaBinder) service).getService();
            mService.setSuppressNotifications(true);
            mService.registerObserver(mObserver);
            mService.clearChatNotifications(); // Clear chat notifications on resume.
            if (mDrawerAdapter != null) {
                mDrawerAdapter.notifyDataSetChanged();
            }

            for (HumlaServiceFragment fragment : new ArrayList<>(mServiceFragments)) {
                fragment.setServiceBound(true);
            }

            // Re-show server list if we're showing a fragment that depends on the service.
            if (getSupportFragmentManager().findFragmentById(R.id.content_frame) instanceof HumlaServiceFragment &&
                    !mService.isConnected()) {
                loadDrawerFragment(DrawerAdapter.ITEM_PRESETS);
            }
            updateConnectionState(mService);

            checkAndAttemptAutoConnect();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
        }
    };

    /**
     * Once per activity: if the service's start-up connect is due, ask the runtime permissions a
     * hand-made connect asks, then let the service connect (see {@link #connectToServerWithPerm}).
     */
    private void checkAndAttemptAutoConnect() {
        if (mAutoConnectAttempted || mUserManuallyDisconnected || mService == null) {
            return;
        }
        mService.getStartupAutoConnector().checkDueForActivity(mUserManuallyDisconnected, () -> {
            if (mAutoConnectAttempted || mUserManuallyDisconnected || isFinishing() || isDestroyed()) {
                return;
            }
            mAutoConnectAttempted = true;
            mStartupConnectPending = true;
            connectToServerWithPerm();
        });
    }

    private final HumlaObserver mObserver = new HumlaObserver() {
        @Override
        public void onConnected() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            // A reconnect must not throw the user off the map; it resubscribes by itself.
            if (!(getSupportFragmentManager().findFragmentById(R.id.content_frame) instanceof MapFragment)) {
                loadDrawerFragment(DrawerAdapter.ITEM_SERVER);
            }

            if (mDrawerAdapter != null) {
                mDrawerAdapter.notifyDataSetChanged();
            }
            supportInvalidateOptionsMenu();

            updateConnectionState(getService());
        }

        @Override
        public void onConnecting() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            updateConnectionState(getService());
        }

        @Override
        public void onDisconnected(HumlaException e) {
            if (isFinishing() || isDestroyed()) {
                mPendingReconnectServer = null;
                return;
            }
            if (mPendingReconnectServer != null) {
                Server nextServer = mPendingReconnectServer;
                mPendingReconnectServer = null;
                connectToServer(nextServer);
                return;
            }

            // Re-show server list if we're showing a fragment that depends on the service.
            if (getSupportFragmentManager().findFragmentById(R.id.content_frame) instanceof HumlaServiceFragment) {
                loadDrawerFragment(DrawerAdapter.ITEM_PRESETS);
            }
            if (mDrawerAdapter != null) {
                mDrawerAdapter.notifyDataSetChanged();
            }
            supportInvalidateOptionsMenu();

            updateConnectionState(getService());
        }

        @Override
        public void onPermissionDenied(String reason) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            dismissDialogSafely(mPermissionDeniedDialog);
            mPermissionDeniedDialog = new MaterialAlertDialogBuilder(MumlaActivity.this)
                    .setTitle(R.string.perm_denied)
                    .setMessage(reason)
                    .show();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        mSettings = Settings.getInstance(this);
        mRuntimeState = RuntimeState.getInstance(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (savedInstanceState != null) {
            mServerPendingPerm = savedInstanceState.getParcelable(STATE_PENDING_SERVER);
            mPermPostNotificationsAsked = savedInstanceState.getBoolean(STATE_PERM_NOTIF_ASKED, false);
            mPermLocationAsked = savedInstanceState.getBoolean(STATE_PERM_LOC_ASKED, false);
            mAutoConnectAttempted = savedInstanceState.getBoolean(STATE_AUTO_CONNECT_ATTEMPTED, false);
            mUserManuallyDisconnected = savedInstanceState.getBoolean(STATE_USER_MANUALLY_DISCONNECTED, false);
        }

        // Measure cold-start Time-To-Initial-Display (TTID) once per process
        if (savedInstanceState == null && sColdStartRecorded.compareAndSet(false, true)) {
            final View contentFrame = findViewById(R.id.content_frame);
            if (contentFrame != null) {
                contentFrame.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        contentFrame.getViewTreeObserver().removeOnPreDrawListener(this);
                        long appStart = MumlaApplication.getAppCreateElapsedMs();
                        if (appStart > 0L) {
                            long ttidMs = Math.max(0L, SystemClock.elapsedRealtime() - appStart);
                            TelemetryStore.getInstance(getApplicationContext())
                                    .recordLatencyMs(TelemetryCodes.COLD_START_TTID_MS, ttidMs);
                        }
                        return true;
                    }
                });
            }
        }

        Toolbar toolbar = findViewById(R.id.toolbar);
        DisplayClarityHelper.applyCompactToolbar(this, toolbar);
        setSupportActionBar(toolbar);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (mService != null && mService.isConnected()) {
                    Server target = mService.getTargetServer();
                    String serverName = target != null ? target.getName() : "";
                    dismissDialogSafely(mDisconnectDialog);
                    mDisconnectDialog = new MaterialAlertDialogBuilder(MumlaActivity.this)
                            .setMessage(getString(R.string.disconnectSure, serverName))
                            .setPositiveButton(R.string.confirm, (dialog, which) -> {
                                mUserManuallyDisconnected = true;
                                mRuntimeState.setUserDisconnected(true);
                                if (mService != null) {
                                    mService.disconnect();
                                }
                                loadDrawerFragment(DrawerAdapter.ITEM_PRESETS);
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });

        mDatabase = MumlaSQLiteDatabase.getInstance(this);
        ServerConfigSync.getInstance(this).addListener(mServerConfigListener);
        scheduleBackgroundStartupSync(true);
        // With the screen dark this activity is never resumed, so it never binds or connects: the service does.
        MumlaService.requestAutoConnect(this);
        AppUpdaterManager.cleanupOnStartup(this);

        mDrawerLayout = findViewById(R.id.drawer_layout);
        mMainContentContainer = (ViewGroup) mDrawerLayout.getChildAt(0);
        mDrawerList = findViewById(R.id.left_drawer);

        View headerView = getLayoutInflater().inflate(R.layout.list_drawer_headerlogo, mDrawerList, false);
        mDrawerList.addHeaderView(headerView, null, false);

        mDrawerList.setOnItemClickListener(this);
        mDrawerAdapter = new DrawerAdapter(this, this);
        mDrawerList.setAdapter(mDrawerAdapter);
        mDrawerToggle = new ActionBarDrawerToggle(this, mDrawerLayout, toolbar, R.string.drawer_open, R.string.drawer_close) {
            @Override
            public void onDrawerClosed(View drawerView) {
                if (mMainContentContainer != null) {
                    mMainContentContainer.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
                }
                View contentFrame = findViewById(R.id.content_frame);
                if (contentFrame != null) {
                    contentFrame.requestFocus();
                }
                supportInvalidateOptionsMenu();
            }

            @Override
            public void onDrawerStateChanged(int newState) {
                super.onDrawerStateChanged(newState);
                if (mDrawerLayout != null && mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                    focusFirstDrawerItem();
                }
                // Prevent push to talk from getting stuck on when the drawer is opened.
                IMumlaService service = getService();
                if (service != null && service.isConnected() && !mSettings.isPushToTalkToggle()
                        && SessionGateway.of(service).isTalking()) {
                    service.onTalkKeyUp();
                }
            }

            @Override
            public void onDrawerOpened(View drawerView) {
                supportInvalidateOptionsMenu();
                focusFirstDrawerItem();
            }
        };

        mDrawerLayout.addDrawerListener(mDrawerToggle);
        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setDisplayHomeAsUpEnabled(true);
            actionBar.setHomeButtonEnabled(true);
        }

        if (savedInstanceState == null) {
            if (getIntent() != null && getIntent().hasExtra(EXTRA_DRAWER_FRAGMENT)) {
                loadDrawerFragment(getIntent().getIntExtra(EXTRA_DRAWER_FRAGMENT,
                        DrawerAdapter.ITEM_PRESETS));
            } else {
                loadDrawerFragment(DrawerAdapter.ITEM_PRESETS);
            }

            // If we're given a Mumble URL to show, open up a server edit fragment.
            if (getIntent() != null && Intent.ACTION_VIEW.equals(getIntent().getAction())) {
                String url = getIntent().getDataString();
                try {
                    Server server = MumbleURLParser.parseURL(url);
                    DialogFragment fragment = ServerEditFragment.createServerEditDialog(
                            MumlaActivity.this, server, ServerEditFragment.Action.CONNECT_ACTION, true);
                    fragment.show(getSupportFragmentManager(), "url_edit");
                } catch (MalformedURLException e) {
                    Toast.makeText(this, getString(R.string.mumble_url_parse_failed), Toast.LENGTH_LONG).show();
                    Log.w(TAG, "Failed to parse mumble URL", e);
                }
            }
        }

        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        // No show-when-locked / turn-screen-on: a locked phone stays locked (no PTT on the lock
        // screen), and the radios have no keyguard to show over.
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mServerPendingPerm != null) {
            outState.putParcelable(STATE_PENDING_SERVER, mServerPendingPerm);
        }
        outState.putBoolean(STATE_PERM_NOTIF_ASKED, mPermPostNotificationsAsked);
        outState.putBoolean(STATE_PERM_LOC_ASKED, mPermLocationAsked);
        outState.putBoolean(STATE_AUTO_CONNECT_ATTEMPTED, mAutoConnectAttempted);
        outState.putBoolean(STATE_USER_MANUALLY_DISCONNECTED, mUserManuallyDisconnected);
    }

    /**
     * Opens the DB (first time) and syncs mumla_config.json off the main thread. ServerConfigSync
     * skips an unchanged file; a change comes back through {@link #mServerConfigListener}, and the
     * service decides what it does to the connection.
     */
    private void scheduleBackgroundStartupSync(final boolean initialOpen) {
        final MumlaDatabase db = mDatabase;
        if (db == null) {
            return;
        }
        final ServerConfigSync sync = ServerConfigSync.getInstance(this);
        AppExecutors.io().execute(() -> {
            try {
                if (initialOpen) {
                    db.open();
                }
                sync.syncBlocking(false);
            } catch (Exception e) {
                Log.w(TAG, "Background DB/Config sync failed", e);
            }
        });
    }

    /** The presets changed: refresh the list on screen. */
    private final ServerConfigSync.Listener mServerConfigListener = change -> {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        Fragment current = getSupportFragmentManager().findFragmentById(R.id.content_frame);
        if (current instanceof ServerListFragment) {
            ((ServerListFragment) current).updateServers();
        }
    };

    @Override
    protected void onPostCreate(Bundle savedInstanceState) {
        super.onPostCreate(savedInstanceState);
        mDrawerToggle.syncState();
    }

    /** Every key press and touch delivered to this activity restarts the idle pocket-lock count. */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (mService != null) {
            mService.notifyUserActivity();
        }
    }

    @Override
    protected void onResumeFragments() {
        super.onResumeFragments();
        mDrawerNavigator.runPending();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mService != null) {
            mService.notifyUserActivity(); // back from the pocket lock or another app
        }
        TelemetryStore.getInstance(this).startMainLooperWatchdog();
        scheduleBackgroundStartupSync(false);
        Intent connectIntent = new Intent(this, MumlaService.class);
        mServiceBound = bindService(connectIntent, mConnection, BIND_AUTO_CREATE);
    }

    @Override
    protected void onPause() {
        TelemetryStore.getInstance(this).stopMainLooperWatchdog();
        super.onPause();
        dismissDialogSafely(mErrorDialog);
        mErrorDialog = null;
        dismissDialogSafely(mCancelReconnectDialog);
        mCancelReconnectDialog = null;
        dismissDialogSafely(mConnectingDialog);
        mConnectingDialog = null;
        dismissDialogSafely(mPermissionDeniedDialog);
        mPermissionDeniedDialog = null;
        dismissDialogSafely(mDisconnectDialog);
        mDisconnectDialog = null;
        dismissDialogSafely(mReconnectDialog);
        mReconnectDialog = null;

        if (mService != null) {
            for (HumlaServiceFragment fragment : new ArrayList<>(mServiceFragments)) {
                fragment.setServiceBound(false);
            }
            mService.unregisterObserver(mObserver);
            mService.setSuppressNotifications(false);
        }
        if (mServiceBound) {
            try {
                unbindService(mConnection);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "unbindService ignored: " + e.getMessage());
            }
            mServiceBound = false;
        }
        mService = null;
    }

    @Override
    protected void onDestroy() {
        ServerConfigSync.getInstance(this).removeListener(mServerConfigListener);
        super.onDestroy();
    }

    private static void dismissDialogSafely(@Nullable AlertDialog dialog) {
        if (dialog != null) {
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (IllegalArgumentException ignored) {
                // Window already detached
            }
        }
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem disconnectButton = menu.findItem(R.id.action_disconnect);
        if (disconnectButton != null) {
            disconnectButton.setVisible(mService != null && mService.isConnected());
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.mumla, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NotNull MenuItem item) {
        if (mDrawerToggle.onOptionsItemSelected(item))
            return true;
        if (item.getItemId() == R.id.action_disconnect) {
            mUserManuallyDisconnected = true;
            mRuntimeState.setUserDisconnected(true);
            IMumlaService service = getService();
            if (service != null) {
                service.disconnect();
            }
            return true;
        }
        return false;
    }

    @Override
    public void onConfigurationChanged(@NotNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mDrawerToggle.onConfigurationChanged(newConfig);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return mKeyRouter.dispatch(event.getKeyCode(), event.getAction()) || super.dispatchKeyEvent(event);
    }

    /** Page content first; if the page has nothing focusable, the toolbar (drawer button, ＋). */
    private boolean recoverPageFocus() {
        View contentFrame = findViewById(R.id.content_frame);
        if (contentFrame != null && contentFrame.requestFocus()) {
            return true;
        }
        return mMainContentContainer != null && mMainContentContainer.requestFocus();
    }

    private void focusFirstDrawerItem() {
        if (mMainContentContainer != null) {
            mMainContentContainer.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        if (mDrawerList == null) {
            return;
        }
        mDrawerList.post(() -> {
            if (mDrawerList == null || mDrawerLayout == null
                    || !mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                return;
            }
            mDrawerList.setFocusable(true);
            mDrawerList.setFocusableInTouchMode(true);
            mDrawerList.requestFocusFromTouch();
            android.widget.ListAdapter adapter = mDrawerList.getAdapter();
            if (adapter != null) {
                for (int i = 0; i < adapter.getCount(); i++) {
                    if (adapter.isEnabled(i)) {
                        mDrawerList.setSelection(i);
                        break;
                    }
                }
            }
        });
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return mKeyRouter.onKeyDown(keyCode, event.getRepeatCount()) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return mKeyRouter.onKeyUp(keyCode) || super.onKeyUp(keyCode, event);
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        mDrawerLayout.closeDrawers();
        loadDrawerFragment((int) id);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.hasExtra(EXTRA_DRAWER_FRAGMENT)) {
            int fragmentId = intent.getIntExtra(EXTRA_DRAWER_FRAGMENT, DrawerAdapter.ITEM_PRESETS);
            loadDrawerFragment(fragmentId);
        }
    }

    /** Loads a fragment from the drawer safely (see {@link DrawerNavigator}). */
    private void loadDrawerFragment(int fragmentId) {
        mDrawerNavigator.show(fragmentId);
    }

    public void connectToServer(final Server server) {
        mStartupConnectPending = false;
        mServerPendingPerm = server;
        connectToServerWithPerm();
    }

    public void connectToServerWithPerm() {
        ConnectPermissionFlow.Step step = ConnectPermissionFlow.next(new ConnectPermissionFlow.State(
                Build.VERSION.SDK_INT,
                isGranted(Manifest.permission.RECORD_AUDIO),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && isGranted(Manifest.permission.POST_NOTIFICATIONS),
                mPermPostNotificationsAsked,
                LocationPermissions.hasAny(MumlaActivity.this),
                mPermLocationAsked,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && isGranted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                mRuntimeState.isBackgroundLocationAsked()));
        switch (step) {
            case RECORD_AUDIO:
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{Manifest.permission.RECORD_AUDIO},
                        PERMISSIONS_REQUEST_RECORD_AUDIO);
                return;
            case POST_NOTIFICATIONS:
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        PERMISSIONS_REQUEST_POST_NOTIFICATIONS);
                return;
            case LOCATION:
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                        },
                        PERMISSIONS_REQUEST_LOCATION);
                return;
            case BACKGROUND_LOCATION:
                mRuntimeState.setBackgroundLocationAsked();
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION},
                        PERMISSIONS_REQUEST_BACKGROUND_LOCATION);
                return;
            default:
                break;
        }

        if (mServerPendingPerm == null && mStartupConnectPending) {
            mStartupConnectPending = false;
            if (mService != null) {
                mService.getStartupAutoConnector().connectNowForActivity(mUserManuallyDisconnected);
            }
            return;
        }
        if (mServerPendingPerm == null) {
            Log.w(TAG, "No pending server after getting permissions");
            TelemetryStore.getInstance(this).recordEvent(TelemetryCodes.UI_NO_PENDING_SERVER, 1, 0);
            return;
        }

        final Server server = mServerPendingPerm;
        mServerPendingPerm = null;

        // Check if we're already connected to a server; if so, inform user.
        if (mService != null && mService.isConnected()) {
            dismissDialogSafely(mReconnectDialog);
            mReconnectDialog = new MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.reconnect_dialog_message)
                    .setPositiveButton(R.string.connect, (dialog, which) -> {
                        if (mService != null && mService.isConnected()) {
                            mPendingReconnectServer = server;
                            mService.disconnect();
                        } else {
                            connectToServer(server);
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }

        mUserManuallyDisconnected = false;
        mRuntimeState.setUserDisconnected(false);
        if (server.isSaved()) {
            mRuntimeState.setLastServer(server.getId());
        }

        ServerConnectTask connectTask = new ServerConnectTask(this, mDatabase);
        connectTask.execute(server);
    }

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == PERMISSIONS_REQUEST_BACKGROUND_LOCATION) {
            // Granted or not (the settings page may also come back with no result): carry on connecting.
            connectToServerWithPerm();
            return;
        }
        if (grantResults.length == 0) {
            return;
        }

        switch (requestCode) {
            case PERMISSIONS_REQUEST_RECORD_AUDIO:
                if (grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    connectToServerWithPerm();
                } else {
                    Toast.makeText(MumlaActivity.this, getString(R.string.grant_perm_microphone),
                            Toast.LENGTH_LONG).show();
                }
                break;
            case PERMISSIONS_REQUEST_POST_NOTIFICATIONS:
                mPermPostNotificationsAsked = true;
                if (grantResults[0] == PackageManager.PERMISSION_DENIED) {
                    if (ActivityCompat.shouldShowRequestPermissionRationale(MumlaActivity.this,
                            Manifest.permission.POST_NOTIFICATIONS)) {
                        Toast.makeText(MumlaActivity.this,
                                getString(R.string.grant_perm_notifications), Toast.LENGTH_LONG).show();
                    }
                }
                connectToServerWithPerm();
                break;
            case PERMISSIONS_REQUEST_LOCATION:
                mPermLocationAsked = true;
                connectToServerWithPerm();
                break;
        }
    }

    /**
     * Updates the activity to represent the connection state of the given service.
     */
    private void updateConnectionState(@Nullable IHumlaService service) {
        dismissDialogSafely(mConnectingDialog);
        mConnectingDialog = null;
        dismissDialogSafely(mErrorDialog);
        mErrorDialog = null;

        IMumlaService mumla = getService();
        if (mumla == null || !(mumla.isReconnecting() || mumla.isRetryAttempt())) {
            dismissDialogSafely(mCancelReconnectDialog); // nothing left to cancel
            mCancelReconnectDialog = null;
        }

        if (service == null || isFinishing() || isDestroyed()) {
            return;
        }

        switch (service.getConnectionState()) {
            case CONNECTING:
                if (mumla != null && mumla.isOutageAcknowledged()) {
                    break;
                }
                Server server = service.getTargetServer();
                String host = server != null ? server.getHost() : "";
                mConnectingDialog = new MaterialAlertDialogBuilder(this)
                        .setTitle(getString(R.string.connecting_to_server, host))
                        .setView(R.layout.dialog_progress)
                        .setCancelable(true)
                        .setOnCancelListener(dialog -> {
                            IMumlaService currentService = getService();
                            if (currentService != null && currentService.isRetryAttempt()) {
                                // Closing the window is no wish to stop reconnecting.
                                currentService.acknowledgeOutage();
                                return;
                            }
                            if (currentService != null) {
                                currentService.disconnect();
                            }
                            Toast.makeText(MumlaActivity.this, R.string.cancelled,
                                    Toast.LENGTH_SHORT).show();
                        })
                        .create();
                mConnectingDialog.show();
                break;
            case CONNECTION_LOST:
                IMumlaService current = getService();
                if (current != null && !current.isErrorShown()) {
                    HumlaException error = current.getConnectionError();
                    mErrorDialog = showConnectionError(ConnectionErrorPresenter.present(
                            DisconnectInfo.from(error, current.isReconnecting()), error != null));
                }
                break;
        }
    }

    /** Builds and shows the "connection lost" dialog described by {@code spec}. */
    private AlertDialog showConnectionError(@NonNull ConnectionErrorPresenter.DialogSpec spec) {
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this);
        builder.setTitle(spec.title);
        String message = spec.messageUnknown ? getString(R.string.unknown) : spec.message;
        if (spec.reconnectDetail != null) {
            message = message + "\n\n" + getString(R.string.attempting_reconnect, spec.reconnectDetail);
        }
        builder.setMessage(message);
        final EditText passwordField;
        if (spec.passwordField) {
            passwordField = new EditText(this);
            passwordField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            passwordField.setHint(R.string.password);
            builder.setView(passwordField);
        } else {
            passwordField = null;
        }
        builder.setPositiveButton(spec.positiveLabel,
                (dialog, which) -> runErrorAction(spec.positive, passwordField));
        if (spec.negative != null) {
            builder.setNegativeButton(spec.negativeLabel,
                    (dialog, which) -> runErrorAction(spec.negative, passwordField));
        }
        builder.setCancelable(false);
        AlertDialog shown = builder.show();
        Button positive = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive != null && passwordField == null) {
            positive.requestFocus(); // with keys only, OK must not land on cancel
        }
        return shown;
    }

    private void runErrorAction(@NonNull ConnectionErrorPresenter.Action action,
                                @Nullable EditText passwordField) {
        IMumlaService s = getService();
        switch (action) {
            case KEEP_RECONNECTING:
                if (s != null) {
                    s.acknowledgeOutage();
                }
                break;
            case CONFIRM_CANCEL_RECONNECT:
                if (s != null) {
                    s.acknowledgeOutage(); // no retry window over the question
                    mCancelReconnectDialog = showConnectionError(ConnectionErrorPresenter
                            .confirmCancelReconnect(getString(R.string.cancel_reconnect_confirm)));
                }
                break;
            case CANCEL_RECONNECT:
                if (s != null) {
                    s.cancelReconnect();
                    s.markErrorShown();
                }
                break;
            case RECONNECT_WITH_PASSWORD: {
                Server server = s != null ? s.getTargetServer() : null;
                if (server == null || passwordField == null) {
                    return;
                }
                server.setPassword(passwordField.getText().toString());
                if (server.isSaved() && mDatabase != null) {
                    final ServerStore db = mDatabase;
                    // Only the password: this Server carries the name we asked for, not the one saved.
                    final long id = server.getId();
                    final String password = server.getPassword();
                    AppExecutors.io().execute(() -> db.updatePassword(id, password));
                }
                connectToServer(server);
                break;
            }
            case RECONNECT: {
                Server target = s != null ? s.getTargetServer() : null;
                if (s != null) {
                    s.markErrorShown();
                }
                if (target != null) {
                    connectToServer(target);
                }
                break;
            }
            default:
                if (s != null) {
                    s.markErrorShown();
                }
                break;
        }
    }

    @Override
    public IMumlaService getService() {
        return mService;
    }

    @Override
    public MumlaDatabase getDatabase() {
        return mDatabase;
    }

    @Override
    public void addServiceFragment(HumlaServiceFragment fragment) {
        if (!mServiceFragments.contains(fragment)) {
            mServiceFragments.add(fragment);
        }
    }

    @Override
    public void removeServiceFragment(HumlaServiceFragment fragment) {
        mServiceFragments.remove(fragment);
    }

    @Override
    public boolean isConnected() {
        return mService != null && mService.isConnected();
    }

    @Override
    public String getConnectedServerName() {
        if (mService != null && mService.isConnected()) {
            Server server = mService.getTargetServer();
            if (server != null) {
                return server.getName().isEmpty() ? server.getHost() : server.getName();
            }
        }
        return "";
    }

    @Override
    public void onServerEdited(ServerEditFragment.Action action, Server server) {
        if (server == null) {
            return;
        }
        switch (action) {
            case ADD_ACTION:
                AppExecutors.io().execute(() -> {
                    if (mDatabase != null) {
                        mDatabase.addServer(server);
                    }
                    AppExecutors.runOnMain(() -> loadDrawerFragment(DrawerAdapter.ITEM_FAVOURITES));
                });
                break;
            case EDIT_ACTION:
                AppExecutors.io().execute(() -> {
                    if (mDatabase != null) {
                        mDatabase.updateServer(server);
                    }
                    AppExecutors.runOnMain(() -> loadDrawerFragment(DrawerAdapter.ITEM_FAVOURITES));
                });
                break;
            case CONNECT_ACTION:
                connectToServer(server);
                break;
        }
    }
}
