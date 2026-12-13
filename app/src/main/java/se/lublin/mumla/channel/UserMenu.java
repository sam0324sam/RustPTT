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
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

import androidx.appcompat.widget.PopupMenu;
import androidx.fragment.app.FragmentManager;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.mumla.R;

/**
 * Simplified user popup menu: local mute, ignore messages, and (admins only) move to channel.
 */
public class UserMenu implements PermissionsPopupMenu.IOnMenuPrepareListener, PopupMenu.OnMenuItemClickListener {
    private static final String TAG = UserMenu.class.getName();

    private final Context mContext;
    private final IUser mUser;
    private final IHumlaService mService;
    private final IUserLocalStateListener mStateListener;

    public UserMenu(Context context, IUser user, IHumlaService service,
                    FragmentManager fragmentManager, IUserLocalStateListener stateListener) {
        mContext = context;
        mUser = user;
        mService = service;
        mStateListener = stateListener;
    }

    @Override
    public void onMenuPrepare(Menu menu, int permissions) {
        boolean self;
        try {
            self = mUser.getSession() == mService.HumlaSession().getSessionId();
        } catch (IllegalStateException e) {
            Log.d(TAG, "exception in onMenuPrepare: " + e);
            return;
        }
        menu.findItem(R.id.context_local_mute).setVisible(!self);
        menu.findItem(R.id.context_ignore_messages).setVisible(!self);
        menu.findItem(R.id.context_local_mute).setChecked(mUser.isLocalMuted());
        menu.findItem(R.id.context_ignore_messages).setChecked(mUser.isLocalIgnored());
        menu.findItem(R.id.context_move_user).setVisible(ChannelAdmin.canMoveUser(permissions, self));
    }

    @Override
    public boolean onMenuItemClick(final MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.context_local_mute) {
            mUser.setLocalMuted(!mUser.isLocalMuted());
            mStateListener.onLocalUserStateUpdated(mUser);
            return true;
        } else if (itemId == R.id.context_ignore_messages) {
            mUser.setLocalIgnored(!mUser.isLocalIgnored());
            mStateListener.onLocalUserStateUpdated(mUser);
            return true;
        } else if (itemId == R.id.context_move_user) {
            showMoveDialog();
            return true;
        }
        return false;
    }

    private void showMoveDialog() {
        final List<ChannelAdmin.Entry> entries;
        try {
            if (!mService.isConnected()) return;
            IChannel root = mService.HumlaSession().getRootChannel();
            IChannel current = mUser.getChannel();
            if (root == null) return;
            entries = ChannelAdmin.flatten(ChannelAdmin.fromChannel(root),
                    current != null ? current.getId() : -1);
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            Log.d(TAG, "move dialog ignored while disconnected: " + e);
            return;
        }
        if (entries.isEmpty()) return;

        CharSequence[] labels = new CharSequence[entries.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = entries.get(i).label;

        new MaterialAlertDialogBuilder(mContext)
                .setTitle(mContext.getString(R.string.move_user_title, mUser.getName()))
                .setItems(labels, (dialog, which) -> {
                    int targetId = entries.get(which).id;
                    try {
                        if (mService.isConnected()) {
                            mService.HumlaSession().moveUserToChannel(mUser.getSession(), targetId);
                        }
                    } catch (HumlaDisconnectedException | IllegalStateException e) {
                        Log.d(TAG, "moveUserToChannel ignored while disconnected: " + e);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    public void showPopup(View anchor) {
        PermissionsPopupMenu popupMenu = new PermissionsPopupMenu(mContext, anchor,
                R.menu.context_user, this, this, mUser.getChannel(), mService);
        popupMenu.show();
    }

    public interface IUserLocalStateListener {
        void onLocalUserStateUpdated(IUser user);
    }
}
