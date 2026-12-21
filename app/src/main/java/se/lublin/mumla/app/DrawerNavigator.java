package se.lublin.mumla.app;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import se.lublin.mumla.R;
import se.lublin.mumla.channel.ChannelFragment;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.map.MapFragment;
import se.lublin.mumla.preference.SettingsActivity;
import se.lublin.mumla.channel.ServerInfoFragment;
import se.lublin.mumla.servers.ServerListFragment;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Switches the page shown in the activity's content frame for a drawer item. A switch asked while
 * the fragment state is saved is kept and run by {@link #runPending()} (from onResumeFragments).
 */
public final class DrawerNavigator {
    private static final String TAG = "DrawerNavigator";

    /** What a drawer item opens. */
    public enum Kind {
        /** A fragment in the content frame. */
        FRAGMENT,
        /** The settings activity. */
        SETTINGS,
        /** Needs a connection: say so and stay. */
        NOT_CONNECTED,
        /** Nothing (unknown item, or not for this device). */
        NONE
    }

    /** The resolved target of a drawer item. Pure data. */
    public static final class Target {
        @NonNull public final Kind kind;
        @Nullable public final Class<? extends Fragment> fragmentClass;
        /** For a server list: {@link MumlaDatabase#SOURCE_PRESET} or SOURCE_MANUAL; else -1. */
        public final int serverSource;

        Target(@NonNull Kind kind, @Nullable Class<? extends Fragment> fragmentClass, int serverSource) {
            this.kind = kind;
            this.fragmentClass = fragmentClass;
            this.serverSource = serverSource;
        }

        static Target of(Kind kind) {
            return new Target(kind, null, -1);
        }
    }

    /** Pure: what drawer item {@code id} opens. The map is phone only and opens without a connection. */
    @NonNull
    public static Target resolve(int id, boolean connected, boolean phone) {
        switch (id) {
            case DrawerAdapter.ITEM_SERVER:
                return new Target(Kind.FRAGMENT, ChannelFragment.class, -1);
            case DrawerAdapter.ITEM_INFO:
                return connected ? new Target(Kind.FRAGMENT, ServerInfoFragment.class, -1)
                        : Target.of(Kind.NOT_CONNECTED);
            case DrawerAdapter.ITEM_PRESETS:
                return new Target(Kind.FRAGMENT, ServerListFragment.class, MumlaDatabase.SOURCE_PRESET);
            case DrawerAdapter.ITEM_FAVOURITES:
                return new Target(Kind.FRAGMENT, ServerListFragment.class, MumlaDatabase.SOURCE_MANUAL);
            case DrawerAdapter.ITEM_SETTINGS:
                return Target.of(Kind.SETTINGS);
            case DrawerAdapter.ITEM_MAP:
                return phone ? new Target(Kind.FRAGMENT, MapFragment.class, -1) : Target.of(Kind.NONE);
            default:
                return Target.of(Kind.NONE);
        }
    }

    /** What the navigator needs from the activity. */
    public interface Host {
        boolean isConnected();

        boolean isPhone();

        /** The drawer row title for {@code id}, or null. */
        @Nullable
        String drawerTitle(int id);
    }

    private final AppCompatActivity mActivity;
    private final int mContainerId;
    private final Host mHost;
    private int mPendingId = -1;

    public DrawerNavigator(@NonNull AppCompatActivity activity, int containerId, @NonNull Host host) {
        mActivity = activity;
        mContainerId = containerId;
        mHost = host;
    }

    /** Shows drawer item {@code id}; deferred if the fragment state is already saved. */
    public void show(int id) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            return;
        }
        Target target = resolve(id, mHost.isConnected(), mHost.isPhone());
        switch (target.kind) {
            case NOT_CONNECTED:
                Toast.makeText(mActivity, R.string.drawer_not_connected, Toast.LENGTH_SHORT).show();
                return;
            case SETTINGS:
                mActivity.startActivity(new Intent(mActivity, SettingsActivity.class));
                return;
            case NONE:
                return;
            default:
                break;
        }

        FragmentManager fm = mActivity.getSupportFragmentManager();
        if (fm.isStateSaved()) {
            mPendingId = id;
            TelemetryStore.getInstance(mActivity).recordEvent(TelemetryCodes.UI_ACTION_FAILED, 1, id);
            Log.d(TAG, "Deferring loadDrawerFragment(" + id + ") because state is saved");
            return;
        }

        Bundle args = new Bundle();
        if (target.serverSource != -1) {
            args.putInt(ServerListFragment.ARG_SOURCE, target.serverSource);
        }
        String className = target.fragmentClass.getName();
        Fragment fragment = fm.getFragmentFactory().instantiate(mActivity.getClassLoader(), className);
        fragment.setArguments(args);
        fm.beginTransaction()
                .replace(mContainerId, fragment, className)
                .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                .commit();

        String title = mHost.drawerTitle(id);
        if (title == null) {
            title = id == DrawerAdapter.ITEM_INFO ? mActivity.getString(R.string.information)
                    : mActivity.getString(R.string.app_name);
        }
        ActionBar actionBar = mActivity.getSupportActionBar();
        if (actionBar != null) {
            actionBar.setTitle(title);
        }
    }

    /** Runs a switch deferred by {@link #show}. Call from onResumeFragments. */
    public void runPending() {
        if (mPendingId != -1) {
            int id = mPendingId;
            mPendingId = -1;
            show(id);
        }
    }
}
