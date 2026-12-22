/*
 * Copyright (C) 2015 Andrew Comminos <andrew@comminos.com>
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
import android.text.InputType;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.appcompat.widget.PopupMenu;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.IChannel;
import se.lublin.mumla.R;
import se.lublin.mumla.service.SessionGateway;

/**
 * Simplified channel popup menu: join, plus add/delete channel for admins.
 */
public class ChannelMenu implements PermissionsPopupMenu.IOnMenuPrepareListener, PopupMenu.OnMenuItemClickListener {
    private static final String TAG = ChannelMenu.class.getName();

    private final Context mContext;
    private final IChannel mChannel;
    private final IHumlaService mService;

    public ChannelMenu(Context context, IChannel channel, IHumlaService service) {
        mContext = context;
        mChannel = channel;
        mService = service;
    }

    @Override
    public void onMenuPrepare(Menu menu, int permissions) {
        // Join is always available; admin items follow server-reported permissions.
        menu.findItem(R.id.context_channel_add)
                .setVisible(ChannelAdmin.canCreateChannel(permissions));
        menu.findItem(R.id.context_channel_delete)
                .setVisible(ChannelAdmin.canDeleteChannel(permissions, mChannel.getId()));
    }

    @Override
    public boolean onMenuItemClick(MenuItem item) {
        if (mService == null || !mService.isConnected()) {
            return false;
        }

        if (item.getItemId() == R.id.context_channel_join) {
            ChannelListFragment.requestJoin(mService, mChannel.getId());
            return true;
        } else if (item.getItemId() == R.id.context_channel_add) {
            showAddDialog();
            return true;
        } else if (item.getItemId() == R.id.context_channel_delete) {
            showDeleteDialog();
            return true;
        }
        return false;
    }

    private void showAddDialog() {
        final EditText input = new EditText(mContext);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint(R.string.channel_add_hint);
        FrameLayout container = new FrameLayout(mContext);
        int pad = (int) (16 * mContext.getResources().getDisplayMetrics().density);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(input);

        new MaterialAlertDialogBuilder(mContext)
                .setTitle(R.string.channel_menu_add)
                .setView(container)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String name = ChannelAdmin.normalizeChannelName(input.getText().toString());
                    if (name == null) return;
                    SessionGateway.of(mService).createChannel(mChannel.getId(), name);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showDeleteDialog() {
        // Murmur deletes the whole subtree and moves every user in it to the parent.
        ChannelAdmin.Node subtree = ChannelAdmin.fromChannel(mChannel);
        int userCount = ChannelAdmin.countUsersInSubtree(subtree);
        int subCount = ChannelAdmin.countSubchannels(subtree);
        String message = subCount > 0
                ? mContext.getString(R.string.channel_delete_confirm_with_subs,
                        mChannel.getName(), userCount, subCount)
                : mContext.getString(R.string.channel_delete_confirm,
                        mChannel.getName(), userCount);
        new MaterialAlertDialogBuilder(mContext)
                .setTitle(R.string.channel_menu_delete)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, (dialog, which) ->
                        SessionGateway.of(mService).removeChannel(mChannel.getId()))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    public void showPopup(View anchor) {
        PermissionsPopupMenu popupMenu = new PermissionsPopupMenu(mContext, anchor,
                R.menu.context_channel, this, this, mChannel, mService);
        popupMenu.show();
    }
}
