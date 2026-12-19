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

import android.content.Context;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.widget.PopupMenu;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import se.lublin.humla.model.Server;
import se.lublin.mumla.R;

/**
 * Created by andrew on 05/05/14.
 */
public abstract class ServerAdapter<E extends Server> extends ArrayAdapter<E> {
    // Shared bounded executor with core timeout so idle server-ping threads shrink to 0 (prevents thread leaks)
    private static final ExecutorService SHARED_PING_EXECUTOR = createSharedPingExecutor();

    private static ExecutorService createSharedPingExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                2, 4, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "ServerPingWorker");
                    t.setDaemon(true);
                    return t;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private final ConcurrentHashMap<Long, ServerInfoResponse> mInfoResponses = new ConcurrentHashMap<>();
    private final Set<Long> mInFlightIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final int mViewResource;
    private boolean mReadOnly;

    public ServerAdapter(Context context, int viewResource, List<E> servers) {
        super(context, 0, servers);
        mViewResource = viewResource;
    }

    private static long serverKey(Server server) {
        if (server.getId() > 0) {
            return server.getId();
        }
        String host = server.getHost() != null ? server.getHost() : "";
        return (((long) host.hashCode()) << 32) | (server.getPort() & 0xFFFFFFFFL);
    }

    /** Read-only lists (preset servers) hide the per-row "more" button. */
    public void setReadOnly(boolean readOnly) {
        mReadOnly = readOnly;
    }

    public void replaceServers(List<E> servers) {
        setNotifyOnChange(false);
        clear();
        if (servers != null) {
            addAll(servers);
        }
        setNotifyOnChange(true);
        notifyDataSetChanged();
    }

    @Override
    public long getItemId(int position) {
        E item = getItem(position);
        return item != null ? item.getId() : -1L;
    }

    @Override
    public View getView(int position, View v, ViewGroup parent) {
        View view = v;
        ViewHolder holder;

        if (view == null) {
            LayoutInflater inflater = LayoutInflater.from(getContext());
            view = inflater.inflate(mViewResource, parent, false);
            holder = new ViewHolder(view);
            view.setTag(holder);
        } else {
            holder = (ViewHolder) view.getTag();
        }

        final E server = getItem(position);
        if (server == null) {
            return view;
        }

        final long key = serverKey(server);
        ServerInfoResponse infoResponse = mInfoResponses.get(key);
        boolean requestExists = infoResponse != null;
        boolean requestFailure = infoResponse != null && infoResponse.isDummy();

        holder.nameText.setText(server.getName());

        if (holder.userText != null) {
            holder.userText.setText(server.getUsername());
        }
        if (holder.addressText != null) {
            holder.addressText.setText(server.getHost()
                    + (server.getPort() == 0 ? "" : ":" + server.getPort()));
        }

        if (holder.moreButton != null) {
            holder.moreButton.setVisibility(mReadOnly ? View.GONE : View.VISIBLE);
            holder.moreButton.setOnClickListener(btn -> onServerOptionsClick(server, btn));
        }

        holder.serverVersionText.setVisibility(!requestExists ? View.INVISIBLE : View.VISIBLE);
        holder.serverUsersText.setVisibility(!requestExists ? View.INVISIBLE : View.VISIBLE);
        holder.serverLatencyText.setVisibility(!requestExists ? View.INVISIBLE : View.VISIBLE);
        holder.serverInfoProgressBar.setVisibility(!requestExists ? View.VISIBLE : View.INVISIBLE);

        if (infoResponse != null && !requestFailure) {
            holder.serverVersionText.setText(getContext().getString(R.string.online) + " (" + infoResponse.getVersionString() + ")");
            holder.serverUsersText.setText(infoResponse.getCurrentUsers() + "/" + infoResponse.getMaximumUsers());
            holder.serverLatencyText.setText(infoResponse.getLatency() + "ms");
        } else if (requestFailure) {
            holder.serverVersionText.setText(R.string.offline);
            holder.serverUsersText.setText("");
            holder.serverLatencyText.setText("");
        }

        // Deduplicated server ping: prevents O(N^2) ping storm across notifyDataSetChanged() calls
        if (infoResponse == null && mInFlightIds.add(key)) {
            ServerInfoTask task = new ServerInfoTask(getContext()) {
                @Override
                protected void onPostExecute(ServerInfoResponse result) {
                    super.onPostExecute(result);
                    mInFlightIds.remove(key);
                    mInfoResponses.put(key, result != null ? result : new ServerInfoResponse());
                    notifyDataSetChanged();
                }

                @Override
                protected void onCancelled() {
                    mInFlightIds.remove(key);
                }
            };
            task.executeOnExecutor(SHARED_PING_EXECUTOR, server);
        }

        return view;
    }

    private void onServerOptionsClick(final Server server, View optionsButton) {
        PopupMenu popupMenu = new PopupMenu(getContext(), optionsButton);
        popupMenu.inflate(getPopupMenuResource());
        popupMenu.setOnMenuItemClickListener(menuItem -> onPopupItemClick(server, menuItem));
        popupMenu.show();
    }

    public abstract int getPopupMenuResource();
    public abstract boolean onPopupItemClick(Server server, MenuItem menuItem);

    private static final class ViewHolder {
        final TextView nameText;
        final TextView userText;
        final TextView addressText;
        final ImageView moreButton;
        final TextView serverVersionText;
        final TextView serverLatencyText;
        final TextView serverUsersText;
        final ProgressBar serverInfoProgressBar;

        ViewHolder(View view) {
            nameText = view.findViewById(R.id.server_row_name);
            userText = view.findViewById(R.id.server_row_user);
            addressText = view.findViewById(R.id.server_row_address);
            moreButton = view.findViewById(R.id.server_row_more);
            serverVersionText = view.findViewById(R.id.server_row_version_status);
            serverLatencyText = view.findViewById(R.id.server_row_latency);
            serverUsersText = view.findViewById(R.id.server_row_usercount);
            serverInfoProgressBar = view.findViewById(R.id.server_row_ping_progress);
        }
    }
}
