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
import android.content.Context;
import android.content.DialogInterface;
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
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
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
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.net.MalformedURLException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.humla.HumlaService;
import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.Server;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.humla.util.HumlaException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.MumbleURLParser;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.channel.ChannelFragment;
import se.lublin.mumla.channel.ServerInfoFragment;
import se.lublin.mumla.db.DatabaseCertificate;
import se.lublin.mumla.db.DatabaseProvider;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.map.MapFragment;
import se.lublin.mumla.preference.MumlaCertificateGenerateTask;
import se.lublin.mumla.preference.SettingsActivity;
import se.lublin.mumla.servers.FavouriteServerListFragment;
import se.lublin.mumla.servers.ServerEditFragment;
import se.lublin.mumla.service.DeviceRole;
import se.lublin.mumla.service.IMumlaService;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.AppUpdaterManager;
import se.lublin.mumla.util.DisplayClarityHelper;
import se.lublin.mumla.util.HumlaServiceFragment;
import se.lublin.mumla.util.HumlaServiceProvider;
import se.lublin.mumla.util.MumlaTrustStore;
import se.lublin.mumla.util.ServerConfigFileManager;

public class MumlaActivity extends BaseClarityActivity implements ListView.OnItemClickListener,
        FavouriteServerListFragment.ServerConnectHandler, HumlaServiceProvider, DatabaseProvider,
        DrawerAdapter.DrawerDataProvider, ServerEditFragment.ServerEditListener {
    private static final String TAG = MumlaActivity.class.getName();

    /**
     * If specified, the provided integer drawer fragment ID is shown when the activity is created.
     */
    public static final String EXTRA_DRAWER_FRAGMENT = "drawer_fragment";
    public static final String EXTRA_AUTO_CONNECT = "se.lublin.mumla.AUTO_CONNECT";

    private static final String STATE_PENDING_SERVER = "state_pending_server";
    private static final String STATE_PERM_NOTIF_ASKED = "state_perm_notif_asked";
    private static final String STATE_PERM_LOC_ASKED = "state_perm_loc_asked";
    private static final String STATE_AUTO_CONNECT_ATTEMPTED = "state_auto_connect_attempted";
    private static final String STATE_USER_MANUALLY_DISCONNECTED = "state_user_manually_disconnected";

    private static final AtomicBoolean sColdStartRecorded = new AtomicBoolean(false);
    private static volatile String sLastConfigFingerprint = null;
    private static volatile long sLastPttKeyDownElapsedMs = 0L;

    public static long consumeLastPttKeyDownElapsedMs() {
        long ts = sLastPttKeyDownElapsedMs;
        sLastPttKeyDownElapsedMs = 0L;
        return ts;
    }

    private IMumlaService mService;
    private boolean mServiceBound = false;
    private MumlaDatabase mDatabase;
    private Settings mSettings;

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
    private int mPendingDrawerFragmentId = -1;
    private boolean mPermPostNotificationsAsked = false;
    private boolean mPermLocationAsked = false;

    private boolean mAutoConnectAttempted = false;
    private boolean mUserManuallyDisconnected = false;

    private AlertDialog mConnectingDialog;
    private AlertDialog mErrorDialog;
    private AlertDialog mTlsDialog;
    private AlertDialog mPermissionDeniedDialog;
    private AlertDialog mDisconnectDialog;
    private AlertDialog mReconnectDialog;
    private MumlaCertificateGenerateTask mFirstRunGenerateTask;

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

    private void checkAndAttemptAutoConnect() {
        if (mAutoConnectAttempted || mUserManuallyDisconnected) {
            return;
        }
        if (mSettings == null || !mSettings.isAutoConnectOnStartEnabled()) {
            return;
        }
        if (mService == null || mService.getConnectionState() != HumlaService.ConnectionState.DISCONNECTED) {
            return;
        }
        mAutoConnectAttempted = true;
        attemptAutoConnect();
    }

    private void attemptAutoConnect() {
        final MumlaDatabase db = mDatabase;
        final Settings settings = mSettings;
        if (db == null || settings == null) {
            return;
        }
        UiBackgroundExecutor.execute(() -> {
            Server target = null;
            try {
                List<Server> servers = db.getServers();
                if (servers != null && !servers.isEmpty()) {
                    target = servers.get(0);
                    long lastId = settings.getLastServer();
                    if (lastId != -1) {
                        for (Server s : servers) {
                            if (s.getId() == lastId) {
                                target = s;
                                break;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Error in attemptAutoConnect", e);
            }
            final Server resolvedTarget = target;
            UiBackgroundExecutor.postMain(() -> {
                if (resolvedTarget == null || isFinishing() || isDestroyed() || mUserManuallyDisconnected) {
                    return;
                }
                if (mService != null && mService.getConnectionState() != HumlaService.ConnectionState.DISCONNECTED) {
                    return;
                }
                Log.i(TAG, "Turnkey Auto-Connect: connecting to " + resolvedTarget.getName()
                        + " (" + resolvedTarget.getHost() + ")");
                connectToServer(resolvedTarget);
            });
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
        public void onTLSHandshakeFailed(X509Certificate[] chain) {
            if (chain == null || chain.length == 0 || isFinishing() || isDestroyed()) {
                return;
            }
            IMumlaService service = getService();
            if (service == null) {
                return;
            }
            final Server lastServer = service.getTargetServer();
            if (lastServer == null) {
                return;
            }
            try {
                final X509Certificate x509 = chain[0];
                View layout = getLayoutInflater().inflate(R.layout.certificate_info, null);
                TextView textView = layout.findViewById(R.id.certificate_info_text);
                try {
                    MessageDigest digest1 = MessageDigest.getInstance("SHA-1");
                    MessageDigest digest2 = MessageDigest.getInstance("SHA-256");
                    byte[] certEncoded = x509.getEncoded();
                    String hexDigest1 = formatColonHex(digest1.digest(certEncoded));
                    String hexDigest2 = formatColonHex(digest2.digest(certEncoded));

                    textView.setText(getString(R.string.certificate_info,
                            x509.getSubjectDN().getName(),
                            x509.getNotBefore().toString(),
                            x509.getNotAfter().toString(),
                            hexDigest1,
                            hexDigest2));
                } catch (NoSuchAlgorithmException e) {
                    Log.w(TAG, "Digest algorithm unavailable", e);
                    textView.setText(x509.toString());
                }
                dismissDialogSafely(mTlsDialog);
                mTlsDialog = new MaterialAlertDialogBuilder(MumlaActivity.this)
                        .setTitle(R.string.untrusted_certificate)
                        .setView(layout)
                        .setPositiveButton(R.string.allow, (dialog, which) -> {
                            final Context appContext = getApplicationContext();
                            UiBackgroundExecutor.execute(() -> {
                                boolean saved = false;
                                try {
                                    // One entry per host:port, so two servers on the same host
                                    // (e.g. a test server on another port) don't replace each other.
                                    String alias = lastServer.getHost() + ":" + lastServer.getPort();
                                    KeyStore trustStore = MumlaTrustStore.getTrustStore(appContext);
                                    trustStore.setCertificateEntry(alias, x509);
                                    MumlaTrustStore.saveTrustStore(appContext, trustStore);
                                    saved = true;
                                } catch (Exception e) {
                                    Log.w(TAG, "Failed to save trusted certificate", e);
                                    TelemetryStore.getInstance(appContext).recordEvent("UI-504", 4, 0);
                                }
                                final boolean success = saved;
                                UiBackgroundExecutor.postMain(() -> {
                                    if (success) {
                                        Toast.makeText(appContext, R.string.trust_added, Toast.LENGTH_LONG).show();
                                        if (!isFinishing() && !isDestroyed()) {
                                            connectToServer(lastServer);
                                        }
                                    } else {
                                        Toast.makeText(appContext, R.string.trust_add_failed, Toast.LENGTH_LONG).show();
                                    }
                                });
                            });
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            } catch (CertificateException e) {
                Log.w(TAG, "Failed to read peer X509 certificate", e);
                TelemetryStore.getInstance(MumlaActivity.this).recordEvent("UI-504", 5, 0);
            }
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
                                    .recordLatencyMs("cold_start_ttid_ms", ttidMs);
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

        mDatabase = new MumlaSQLiteDatabase(this);
        scheduleBackgroundStartupSync(true);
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
                if (service != null && service.isConnected() && !mSettings.isPushToTalkToggle()) {
                    try {
                        if (service.HumlaSession().isTalking()) {
                            service.onTalkKeyUp();
                        }
                    } catch (HumlaDisconnectedException | IllegalStateException e) {
                        Log.d(TAG, "Ignored talk stop during drawer drag: " + e.getMessage());
                    }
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

            if (mSettings.isFirstRun()) {
                showFirstRunGuide();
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
     * Offloads DB open + mumla_config.json sync off the main thread with a lastModified/length
     * fingerprint cache so repeated onResume() transitions do not re-parse unchanged files.
     */
    private void scheduleBackgroundStartupSync(final boolean initialOpen) {
        final Context appContext = getApplicationContext();
        final MumlaDatabase db = mDatabase;
        final Settings settings = mSettings;
        if (db == null || settings == null) {
            return;
        }
        UiBackgroundExecutor.execute(() -> {
            try {
                if (initialOpen) {
                    db.open();
                }
                String fingerprint = computeConfigFileFingerprint(appContext);
                if (fingerprint != null && fingerprint.equals(sLastConfigFingerprint)) {
                    return;
                }
                boolean changed = ServerConfigFileManager.syncFromConfigFile(appContext, db, settings).configChanged();
                sLastConfigFingerprint = fingerprint != null ? fingerprint : computeConfigFileFingerprint(appContext);
                if (changed) {
                    UiBackgroundExecutor.postMain(() -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        mAutoConnectAttempted = false;
                        if (mService != null && mService.isConnected()) {
                            mService.disconnect();
                        }
                        Fragment current = getSupportFragmentManager().findFragmentById(R.id.content_frame);
                        if (current instanceof FavouriteServerListFragment) {
                            ((FavouriteServerListFragment) current).updateServers();
                        }
                        checkAndAttemptAutoConnect();
                    });
                }
            } catch (Exception e) {
                Log.w(TAG, "Background DB/Config sync failed", e);
            }
        });
    }

    @Nullable
    private static String computeConfigFileFingerprint(Context context) {
        for (File candidate : ServerConfigFileManager.getCandidateConfigFiles(context)) {
            if (candidate != null && candidate.exists() && candidate.isFile() && candidate.canRead()) {
                return candidate.getAbsolutePath() + "|" + candidate.lastModified() + "|" + candidate.length();
            }
        }
        return null;
    }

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
        if (mPendingDrawerFragmentId != -1) {
            int pendingId = mPendingDrawerFragmentId;
            mPendingDrawerFragmentId = -1;
            loadDrawerFragment(pendingId);
        }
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
        dismissDialogSafely(mConnectingDialog);
        mConnectingDialog = null;
        dismissDialogSafely(mTlsDialog);
        mTlsDialog = null;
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
        if (mFirstRunGenerateTask != null) {
            mFirstRunGenerateTask.dismissDialogSafely();
            mFirstRunGenerateTask = null;
        }
        if (mDatabase != null) {
            mDatabase.close();
        }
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
        // Some branches below consume the key before super (and so onUserInteraction) sees it.
        if (event.getAction() == KeyEvent.ACTION_DOWN && mService != null) {
            mService.notifyUserActivity();
        }
        if (PocketLockActivity.isLockedOrRecentlyUnlocked()) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_F4 || code == 134 ||
                code == KeyEvent.KEYCODE_VOLUME_DOWN || code == 25 ||
                code == KeyEvent.KEYCODE_VOLUME_UP || code == 24 ||
                code == KeyEvent.KEYCODE_DPAD_DOWN || code == 20) {
                return true;
            }
        }
        if (mDrawerLayout != null && mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_LEFT && event.getAction() == KeyEvent.ACTION_DOWN) {
                mDrawerLayout.closeDrawer(GravityCompat.START);
                return true;
            }
            if ((code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_CENTER
                    || code == KeyEvent.KEYCODE_ENTER)
                    && mDrawerList != null
                    && !mDrawerList.hasFocus()) {
                focusFirstDrawerItem();
            }
        }
        if (mSettings == null || event.getKeyCode() != mSettings.getPushToTalkKey()) {
            View focused = getCurrentFocus();
            boolean drawerOpen = mDrawerLayout != null
                    && mDrawerLayout.isDrawerOpen(GravityCompat.START);
            boolean focusStuck = focused == null || focused == mDrawerLayout;
            if (KeyFocusRecovery.shouldRecover(event.getKeyCode(), event.getAction(),
                    drawerOpen, focusStuck) && recoverPageFocus()) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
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
        if (mService != null && keyCode == mSettings.getPushToTalkKey()) {
            if (event.getRepeatCount() == 0) {
                sLastPttKeyDownElapsedMs = SystemClock.elapsedRealtime();
            }
            mService.onTalkKeyDown();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (mService != null && keyCode == mSettings.getPushToTalkKey()) {
            mService.onTalkKeyUp();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        mDrawerLayout.closeDrawers();
        loadDrawerFragment((int) id);
    }

    private void showFirstRunGuide() {
        // Prompt the user to generate a certificate.
        if (mSettings.isUsingCertificate()) {
            mSettings.setFirstRun(false);
            return;
        }
        String msg = getString(R.string.first_run_generate_certificate);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.first_run_generate_certificate_title)
                .setMessage(msg)
                .setPositiveButton(R.string.generate, (DialogInterface dialog, int which) -> {
                    mFirstRunGenerateTask = new MumlaCertificateGenerateTask(MumlaActivity.this) {
                        @Override
                        protected void onPostExecute(DatabaseCertificate result) {
                            super.onPostExecute(result);
                            if (result != null) {
                                Settings.getInstance(getApplicationContext())
                                        .setDefaultCertificateId(result.getId());
                            }
                        }
                    };
                    mFirstRunGenerateTask.execute();
                    mSettings.setFirstRun(false);
                })
                .show();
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

    /**
     * Loads a fragment from the drawer safely (defers if FragmentManager state is already saved).
     */
    private void loadDrawerFragment(int fragmentId) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        Class<? extends Fragment> fragmentClass;
        Bundle args = new Bundle();
        switch (fragmentId) {
            case DrawerAdapter.ITEM_SERVER:
                fragmentClass = ChannelFragment.class;
                break;
            case DrawerAdapter.ITEM_INFO:
                if (mService == null || !mService.isConnected()) {
                    Toast.makeText(this, R.string.drawer_not_connected, Toast.LENGTH_SHORT).show();
                    return;
                }
                fragmentClass = ServerInfoFragment.class;
                break;
            case DrawerAdapter.ITEM_PRESETS:
                fragmentClass = FavouriteServerListFragment.class;
                args.putInt(FavouriteServerListFragment.ARG_SOURCE, MumlaDatabase.SOURCE_PRESET);
                break;
            case DrawerAdapter.ITEM_FAVOURITES:
                fragmentClass = FavouriteServerListFragment.class;
                args.putInt(FavouriteServerListFragment.ARG_SOURCE, MumlaDatabase.SOURCE_MANUAL);
                break;
            case DrawerAdapter.ITEM_SETTINGS:
                Intent prefIntent = new Intent(this, SettingsActivity.class);
                startActivity(prefIntent);
                return;
            case DrawerAdapter.ITEM_MAP:
                // Phone only; opens without a connection and shows what the location book holds.
                if (DeviceRole.current(this) != DeviceRole.PHONE) {
                    return;
                }
                fragmentClass = MapFragment.class;
                break;
            default:
                return;
        }

        FragmentManager fm = getSupportFragmentManager();
        if (fm.isStateSaved()) {
            mPendingDrawerFragmentId = fragmentId;
            TelemetryStore.getInstance(this).recordEvent("UI-501", 1, fragmentId);
            Log.d(TAG, "Deferring loadDrawerFragment(" + fragmentId + ") because state is saved");
            return;
        }

        Fragment fragment = fm.getFragmentFactory().instantiate(getClassLoader(), fragmentClass.getName());
        fragment.setArguments(args);
        fm.beginTransaction()
                .replace(R.id.content_frame, fragment, fragmentClass.getName())
                .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                .commit();

        DrawerAdapter.DrawerRow row = mDrawerAdapter != null ? mDrawerAdapter.getItemWithId(fragmentId) : null;
        String title = (row != null) ? row.title
                : (fragmentId == DrawerAdapter.ITEM_INFO ? getString(R.string.information) : getString(R.string.app_name));
        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setTitle(title);
        }
    }

    public void connectToServer(final Server server) {
        mServerPendingPerm = server;
        connectToServerWithPerm();
    }

    public void connectToServerWithPerm() {
        if (ContextCompat.checkSelfPermission(MumlaActivity.this,
                Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(MumlaActivity.this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    PERMISSIONS_REQUEST_RECORD_AUDIO);
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mPermPostNotificationsAsked) {
            if (ContextCompat.checkSelfPermission(MumlaActivity.this,
                    Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        PERMISSIONS_REQUEST_POST_NOTIFICATIONS);
                return;
            }
        }

        if (!mPermLocationAsked) {
            if (ContextCompat.checkSelfPermission(MumlaActivity.this,
                    Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(MumlaActivity.this,
                    Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(MumlaActivity.this,
                        new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                        },
                        PERMISSIONS_REQUEST_LOCATION);
                return;
            }
        }

        // Phones must locate from the background too ("Allow all the time"). Android 10+ only, asked once,
        // and only after foreground location is granted (Android 11+ refuses both in one request).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !mSettings.isBackgroundLocationAsked()
                && (ContextCompat.checkSelfPermission(MumlaActivity.this,
                Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(MumlaActivity.this,
                Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED)
                && ContextCompat.checkSelfPermission(MumlaActivity.this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            mSettings.setBackgroundLocationAsked();
            ActivityCompat.requestPermissions(MumlaActivity.this,
                    new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION},
                    PERMISSIONS_REQUEST_BACKGROUND_LOCATION);
            return;
        }

        if (mServerPendingPerm == null) {
            Log.w(TAG, "No pending server after getting permissions");
            TelemetryStore.getInstance(this).recordEvent("UI-502", 1, 0);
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
        if (server.isSaved()) {
            mSettings.setLastServer(server.getId());
        }

        ServerConnectTask connectTask = new ServerConnectTask(this, mDatabase);
        connectTask.execute(server);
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

        if (service == null || isFinishing() || isDestroyed()) {
            return;
        }

        switch (service.getConnectionState()) {
            case CONNECTING:
                Server server = service.getTargetServer();
                String host = server != null ? server.getHost() : "";
                mConnectingDialog = new MaterialAlertDialogBuilder(this)
                        .setTitle(getString(R.string.connecting_to_server, host))
                        .setView(R.layout.dialog_progress)
                        .setCancelable(true)
                        .setOnCancelListener(dialog -> {
                            IMumlaService currentService = getService();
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
                    MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(MumlaActivity.this);
                    builder.setTitle(getString(R.string.connectionRefused));
                    HumlaException error = current.getConnectionError();
                    if (error != null && current.isReconnecting()) {
                        builder.setMessage(error.getMessage() + "\n\n"
                                + getString(R.string.attempting_reconnect,
                                error.getCause() != null ? error.getCause().getMessage() : "unknown"));
                        builder.setPositiveButton(R.string.cancel_reconnect, (dialog, which) -> {
                            IMumlaService s = getService();
                            if (s != null) {
                                s.cancelReconnect();
                                s.markErrorShown();
                            }
                        });
                    } else if (error != null &&
                            error.getReason() == HumlaException.HumlaDisconnectReason.REJECT &&
                            error.getReject() != null &&
                            (error.getReject().getType() == Mumble.Reject.RejectType.WrongUserPW ||
                                    error.getReject().getType() == Mumble.Reject.RejectType.WrongServerPW)) {
                        final EditText passwordField = new EditText(this);
                        passwordField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                        passwordField.setHint(R.string.password);
                        builder.setTitle(R.string.invalid_password);
                        builder.setMessage(error.getMessage());
                        builder.setView(passwordField);
                        builder.setPositiveButton(R.string.reconnect, (dialog, which) -> {
                            IMumlaService s = getService();
                            Server server1 = s != null ? s.getTargetServer() : null;
                            if (server1 == null) {
                                return;
                            }
                            String password = passwordField.getText().toString();
                            server1.setPassword(password);
                            if (server1.isSaved() && mDatabase != null) {
                                final MumlaDatabase db = mDatabase;
                                UiBackgroundExecutor.execute(() -> db.updateServer(server1));
                            }
                            connectToServer(server1);
                        });
                        builder.setNegativeButton(android.R.string.cancel, (dialog, which) -> {
                            IMumlaService s = getService();
                            if (s != null) {
                                s.markErrorShown();
                            }
                        });
                    } else if (error != null &&
                            error.getReason() == HumlaException.HumlaDisconnectReason.USER_REMOVE) {
                        // Kicked, e.g. the same name logged in on another device. Auto-reconnect is
                        // off; reconnecting here is the user's choice (it takes the name back).
                        Mumble.UserRemove removal = error.getUserRemove();
                        builder.setTitle(R.string.kicked_title);
                        builder.setMessage(removal != null && !removal.getReason().isEmpty()
                                ? removal.getReason() : error.getMessage());
                        builder.setPositiveButton(R.string.reconnect, (dialog, which) -> {
                            IMumlaService s = getService();
                            Server target = s != null ? s.getTargetServer() : null;
                            if (s != null) {
                                s.markErrorShown();
                            }
                            if (target != null) {
                                connectToServer(target);
                            }
                        });
                        builder.setNegativeButton(android.R.string.cancel, (dialog, which) -> {
                            IMumlaService s = getService();
                            if (s != null) {
                                s.markErrorShown();
                            }
                        });
                    } else {
                        String msg = error != null ? error.getMessage() : getString(R.string.unknown);
                        builder.setMessage(msg);
                        builder.setPositiveButton(android.R.string.ok, (dialog, which) -> {
                            IMumlaService s = getService();
                            if (s != null) {
                                s.markErrorShown();
                            }
                        });
                    }
                    builder.setCancelable(false);
                    mErrorDialog = builder.show();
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
                UiBackgroundExecutor.execute(() -> {
                    if (mDatabase != null) {
                        mDatabase.addServer(server);
                    }
                    UiBackgroundExecutor.postMain(() -> loadDrawerFragment(DrawerAdapter.ITEM_FAVOURITES));
                });
                break;
            case EDIT_ACTION:
                UiBackgroundExecutor.execute(() -> {
                    if (mDatabase != null) {
                        mDatabase.updateServer(server);
                    }
                    UiBackgroundExecutor.postMain(() -> loadDrawerFragment(DrawerAdapter.ITEM_FAVOURITES));
                });
                break;
            case CONNECT_ACTION:
                connectToServer(server);
                break;
        }
    }

    private static String formatColonHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            int b = bytes[i] & 0xFF;
            if (b < 0x10) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(b));
        }
        return sb.toString();
    }
}
