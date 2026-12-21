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
import android.view.View;

import androidx.appcompat.widget.PopupMenu;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.humla.util.IHumlaObserver;

/**
 * Encapsulates a menu requiring permissions.
 * Created by andrew on 19/11/15.
 */
public class PermissionsPopupMenu implements PopupMenu.OnDismissListener {
    private final Context mContext;
    private final IChannel mChannel;
    private final IHumlaService mService;
    private final PopupMenu mMenu;
    private final IOnMenuPrepareListener mPrepareListener;
    /** True while the popup is on screen. */
    private boolean mShowing;
    /** Set once the popup has been reopened after permissions arrived. */
    private boolean mReshownForPermissions;

    private final IHumlaObserver mPermissionsObserver = new HumlaObserver() {
        @Override
        public void onChannelPermissionsUpdated(IChannel channel) {
            if (mChannel.equals(channel)) {
                mPrepareListener.onMenuPrepare(mMenu.getMenu(), getPermissions());
                // AppCompat sizes the popup at show(); items made visible afterwards fall
                // below the fold. Reopen once so the new size includes them.
                if (mShowing && !mReshownForPermissions && getPermissions() != 0) {
                    mReshownForPermissions = true;
                    mMenu.dismiss();
                    mShowing = true;
                    mMenu.show();
                }
            }
        }
    };

    public PermissionsPopupMenu(Context context, View anchor, int menuRes,
                                IOnMenuPrepareListener enforcer,
                                PopupMenu.OnMenuItemClickListener itemClickListener,
                                IChannel channel, IHumlaService service) {
        mContext = context;
        mChannel = channel;
        mService = service;
        mPrepareListener = enforcer;
        mMenu = new PopupMenu(mContext, anchor);
        mMenu.inflate(menuRes);
        mMenu.setOnDismissListener(this);
        mMenu.setOnMenuItemClickListener(itemClickListener);
    }

    private int getPermissions() {
        if (!mService.isConnected()) {
            return 0;
        }
        try {
            IHumlaSession session = mService.HumlaSession();
            int serverPerms = mChannel.getId() == 0 ? session.getPermissions()
                                                    : mChannel.getPermissions();
            IUser self = session.getSessionUser();
            int selfUserId = self != null ? self.getUserId() : -1;
            return ChannelAdmin.effectivePermissions(serverPerms, selfUserId);
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            return 0;
        }
    }

    public void show() {
        mService.registerObserver(mPermissionsObserver);
        if (getPermissions() == 0) {
            // onMenuPrepare will be called once more once permissions have loaded.
            if (mService.isConnected()) {
                try {
                    mService.HumlaSession().requestPermissions(mChannel.getId());
                } catch (HumlaDisconnectedException | IllegalStateException e) {
                    // Disconnected between the check and the call; the menu shows without
                    // admin items, same as getPermissions() returning 0.
                }
            }
        } else {
            mPrepareListener.onMenuPrepare(mMenu.getMenu(), getPermissions());
        }
        mShowing = true;
        mMenu.show();
    }

    public void dismiss() {
        mMenu.dismiss();
    }

    @Override
    public void onDismiss(PopupMenu popupMenu) {
        mShowing = false;
        mService.unregisterObserver(mPermissionsObserver);
    }

    /**
     * An enforcer of channel permissions, disabling menu items as appropriate.
     */
    public interface IOnMenuPrepareListener {
        void onMenuPrepare(Menu menu, int permissions);
    }
}
