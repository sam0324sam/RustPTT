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

package se.lublin.mumla.servers;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.AdapterView.OnItemClickListener;
import android.widget.GridView;
import android.widget.TextView;

import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.model.Server;
import se.lublin.mumla.R;
import se.lublin.mumla.app.UiBackgroundExecutor;
import se.lublin.mumla.db.DatabaseProvider;
import se.lublin.mumla.db.MumlaDatabase;

/**
 * Displays a list of servers, and allows the user to connect and edit them.
 * @author morlunk
 */
public class FavouriteServerListFragment extends Fragment implements OnItemClickListener, FavouriteServerAdapter.FavouriteServerAdapterMenuListener {
    private static final String TAG = FavouriteServerListFragment.class.getName();

    private ServerConnectHandler mConnectHandler;
    private DatabaseProvider mDatabaseProvider;
    private GridView mServerGrid;
    private ServerAdapter<Server> mServerAdapter;
    private int mSource = MumlaDatabase.SOURCE_MANUAL;

    /** Int argument selecting which servers to list: SOURCE_MANUAL (default) or SOURCE_PRESET. */
    public static final String ARG_SOURCE = "source";

    private boolean isPresetMode() {
        return mSource == MumlaDatabase.SOURCE_PRESET;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        mSource = args != null ? args.getInt(ARG_SOURCE, MumlaDatabase.SOURCE_MANUAL)
                : MumlaDatabase.SOURCE_MANUAL;
        // Presets are read-only: no add / quick connect toolbar items.
        setHasOptionsMenu(!isPresetMode());
    }

    @Override
    public void onAttach(Activity activity) {
        super.onAttach(activity);

        try {
            mConnectHandler = (ServerConnectHandler) activity;
            mDatabaseProvider = (DatabaseProvider) activity;
        } catch (ClassCastException e) {
            throw new ClassCastException(activity.toString() + " must implement ServerConnectHandler!");
        }
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container,
                             Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_server_list, container, false);
        mServerGrid = view.findViewById(R.id.server_list_grid);
        mServerGrid.setOnItemClickListener(this);
        View emptyView = view.findViewById(R.id.server_list_grid_empty);
        if (emptyView instanceof TextView) {
            ((TextView) emptyView).setText(isPresetMode() ? R.string.no_preset_servers : R.string.no_servers);
        }
        mServerGrid.setEmptyView(emptyView);

        registerForContextMenu(mServerGrid);
        return view;
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater inflater) {
        super.onCreateOptionsMenu(menu, inflater);
        inflater.inflate(R.menu.fragment_server_list, menu);
    }

    @Override
    public void onResume() {
        super.onResume();
        updateServers();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int itemId = item.getItemId();
        if (itemId == R.id.menu_add_server_item) {
            addServer();
            return true;
        } else if (itemId == R.id.menu_quick_connect) {
            if (isAdded() && getActivity() != null && !getParentFragmentManager().isStateSaved()) {
                ServerEditFragment.createServerEditDialog(getActivity(), null, ServerEditFragment.Action.CONNECT_ACTION, true)
                        .show(getParentFragmentManager(), "serverInfo");
            }
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    public void addServer() {
        if (isAdded() && getActivity() != null && !getParentFragmentManager().isStateSaved()) {
            ServerEditFragment.createServerEditDialog(getActivity(), null, ServerEditFragment.Action.ADD_ACTION, false)
                    .show(getParentFragmentManager(), "serverInfo");
        }
    }

    public void editServer(Server server) {
        if (isAdded() && getActivity() != null && !getParentFragmentManager().isStateSaved()) {
            ServerEditFragment.createServerEditDialog(getActivity(), server, ServerEditFragment.Action.EDIT_ACTION, false)
                    .show(getParentFragmentManager(), "serverInfo");
        }
    }

    public void shareServer(Server server) {
        if (!isAdded() || server == null) {
            return;
        }
        // Build Mumble server URL
        String serverUrl = "mumble://" + server.getHost()
                + (server.getPort() == 0 ? "" : ":" + server.getPort()) + "/";

        Intent intent = new Intent();
        intent.setAction(Intent.ACTION_SEND);
        intent.putExtra(Intent.EXTRA_TEXT, getString(R.string.shareMessage, serverUrl));
        intent.setType("text/plain");
        startActivity(intent);
    }

    public void deleteServer(final Server server) {
        if (!isAdded() || server == null) {
            return;
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setMessage(isPresetMode() ? R.string.confirm_delete_preset_server
                        : R.string.confirm_delete_server)
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    final MumlaDatabase db = mDatabaseProvider != null ? mDatabaseProvider.getDatabase() : null;
                    if (mServerAdapter != null) {
                        mServerAdapter.remove(server);
                    }
                    if (db != null) {
                        UiBackgroundExecutor.execute(() -> {
                            try {
                                db.removeServer(server);
                            } catch (Exception e) {
                                Log.w(TAG, "Failed to remove server from DB", e);
                            }
                        });
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    public void updateServers() {
        final MumlaDatabase db = mDatabaseProvider != null ? mDatabaseProvider.getDatabase() : null;
        if (db == null) {
            return;
        }
        UiBackgroundExecutor.execute(() -> {
            List<Server> fetched;
            try {
                fetched = db.getServers(mSource);
            } catch (Exception e) {
                Log.w(TAG, "Failed to load servers from DB", e);
                fetched = new ArrayList<>();
            }
            final List<Server> servers = fetched != null ? new ArrayList<>(fetched) : new ArrayList<>();
            UiBackgroundExecutor.postMain(() -> {
                if (!isAdded() || getActivity() == null || mServerGrid == null) {
                    return;
                }
                if (mServerAdapter == null) {
                    mServerAdapter = new FavouriteServerAdapter(getActivity(), servers, this, isPresetMode());
                    mServerGrid.setAdapter(mServerAdapter);
                } else {
                    mServerAdapter.replaceServers(servers);
                }
            });
        });
    }

    public List<Server> getServers() {
        if (mDatabaseProvider == null || mDatabaseProvider.getDatabase() == null) {
            return new ArrayList<>();
        }
        return mDatabaseProvider.getDatabase().getServers(mSource);
    }

    @Override
    public void onItemClick(AdapterView<?> arg0, View arg1, int arg2, long arg3) {
        if (mServerAdapter != null && mConnectHandler != null) {
            Server server = mServerAdapter.getItem(arg2);
            if (server != null) {
                mConnectHandler.connectToServer(server);
            }
        }
    }

    public interface ServerConnectHandler {
        void connectToServer(Server server);
    }
}
