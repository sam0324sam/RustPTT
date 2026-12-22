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
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

import androidx.appcompat.widget.PopupMenu;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.mumla.R;
import se.lublin.mumla.service.SessionGateway;

/**
 * User popup menu, opened by a user row's tap, D-pad OK, long press or more button: private
 * message (picks the user as the chat target) and, for admins, move to channel.
 */
public class UserMenu implements PermissionsPopupMenu.IOnMenuPrepareListener, PopupMenu.OnMenuItemClickListener {
    private static final String TAG = UserMenu.class.getName();

    private final Context mContext;
    private final IUser mUser;
    private final IHumlaService mService;
    private final Runnable mPrivateMessage;

    /** {@code privateMessage} makes {@code user} the chat target (what tapping a user row used to do). */
    public UserMenu(Context context, IUser user, IHumlaService service, Runnable privateMessage) {
        mContext = context;
        mUser = user;
        mService = service;
        mPrivateMessage = privateMessage;
    }

    @Override
    public void onMenuPrepare(Menu menu, int permissions) {
        int selfSession = SessionGateway.of(mService).selfSessionId();
        if (selfSession == -1) {
            return;
        }
        boolean self = mUser.getSession() == selfSession;
        menu.findItem(R.id.context_private_message).setVisible(showsPrivateMessage(self));
        menu.findItem(R.id.context_move_user).setVisible(showsMove(permissions, self));
    }

    /** "Private message" is offered on every row but your own. */
    static boolean showsPrivateMessage(boolean self) {
        return !self;
    }

    /** "Move to channel" needs the Move permission in the user's channel, and never on your own row. */
    static boolean showsMove(int permissions, boolean self) {
        return ChannelAdmin.canMoveUser(permissions, self);
    }

    /**
     * Whether the menu of a row has any item to show. A row whose menu would be empty gets no menu:
     * its tap, D-pad OK and long press do nothing and its more button is hidden.
     */
    public static boolean hasVisibleItems(boolean self, int permissions) {
        return showsPrivateMessage(self) || showsMove(permissions, self);
    }

    @Override
    public boolean onMenuItemClick(final MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.context_private_message) {
            mPrivateMessage.run();
            return true;
        } else if (itemId == R.id.context_move_user) {
            showMoveDialog();
            return true;
        }
        return false;
    }

    private void showMoveDialog() {
        IChannel root = SessionGateway.of(mService).rootChannel();
        if (root == null) return;
        IChannel current = mUser.getChannel();
        final List<ChannelAdmin.Entry> entries = ChannelAdmin.flatten(ChannelAdmin.fromChannel(root),
                current != null ? current.getId() : -1);
        if (entries.isEmpty()) return;

        CharSequence[] labels = new CharSequence[entries.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = entries.get(i).label;

        new MaterialAlertDialogBuilder(mContext)
                .setTitle(mContext.getString(R.string.move_user_title, mUser.getName()))
                .setItems(labels, (dialog, which) -> {
                    int targetId = entries.get(which).id;
                    SessionGateway.of(mService).moveUser(mUser.getSession(), targetId);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    public void showPopup(View anchor) {
        PermissionsPopupMenu popupMenu = new PermissionsPopupMenu(mContext, anchor,
                R.menu.context_user, this, this, mUser.getChannel(), mService);
        popupMenu.show();
    }
}
