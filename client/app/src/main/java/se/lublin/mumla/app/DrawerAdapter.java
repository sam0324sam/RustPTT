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

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import se.lublin.mumla.R;
import se.lublin.mumla.service.DeviceRole;

/**
 * Created by andrew on 01/08/13.
 */
public class DrawerAdapter extends ArrayAdapter<DrawerAdapter.DrawerRow> {

    /**
     * Provides context for the drawer module.
     */
    public interface DrawerDataProvider {
        boolean isConnected();
        String getConnectedServerName();
    }

    // Drawer rows, integer value is id
    public static final int HEADER_CONNECTED_SERVER = 0;
    public static final int ITEM_SERVER = 1;
    public static final int ITEM_INFO = 3;
    public static final int HEADER_SERVERS = 5;
    /** Read-only servers pushed from mumla_config.json. */
    public static final int ITEM_PRESETS = 7;
    public static final int ITEM_FAVOURITES = 6;
    public static final int HEADER_GENERAL = 9;
    public static final int ITEM_SETTINGS = 10;
    /** Phone only; radios never see the map. */
    public static final int ITEM_MAP = 11;

    private static final int HEADER_TYPE = 0;
    private static final int ITEM_TYPE = 1;

    public static class DrawerRow {
        int id;
        String title;

        private DrawerRow(int id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    public static class DrawerHeader extends DrawerRow {
        public DrawerHeader(int id, String title) {
            super(id, title);
        }
    }

    public static class DrawerItem extends DrawerRow {
        int icon;

        public DrawerItem(int id, String title, int icon) {
            super(id, title);
            this.icon = icon;
        }
    }

    private final DrawerDataProvider mProvider;

    public DrawerAdapter(Context context, DrawerDataProvider provider) {
        super(context, 0);
        mProvider = provider;
        add(new DrawerAdapter.DrawerHeader(HEADER_CONNECTED_SERVER, context.getString(R.string.drawer_not_connected)));
        add(new DrawerAdapter.DrawerItem(ITEM_SERVER, context.getString(R.string.drawer_server), R.drawable.ic_action_channels));
        add(new DrawerAdapter.DrawerHeader(HEADER_SERVERS, context.getString(R.string.drawer_header_servers)));
        add(new DrawerAdapter.DrawerItem(ITEM_PRESETS, context.getString(R.string.drawer_presets), R.drawable.ic_action_favourite_on));
        add(new DrawerAdapter.DrawerItem(ITEM_FAVOURITES, context.getString(R.string.drawer_favorites), R.drawable.ic_action_favourite_on));
        add(new DrawerAdapter.DrawerHeader(HEADER_GENERAL, context.getString(R.string.general)));
        if (DeviceRole.current(context) == DeviceRole.PHONE) {
            add(new DrawerAdapter.DrawerItem(ITEM_MAP, context.getString(R.string.drawer_map), R.drawable.ic_action_map));
        }
        add(new DrawerAdapter.DrawerItem(ITEM_SETTINGS, context.getString(R.string.action_settings), R.drawable.ic_action_settings));
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View v = convertView;
        int viewType = getItemViewType(position);
        if (v == null) {
            if (viewType == HEADER_TYPE) {
                v = LayoutInflater.from(getContext()).inflate(R.layout.list_drawer_header, parent, false);
                v.setTag(new HeaderHolder(v));
            } else {
                v = LayoutInflater.from(getContext()).inflate(R.layout.list_drawer_item, parent, false);
                v.setTag(new ItemHolder(v));
            }
        }

        if (viewType == HEADER_TYPE) {
            DrawerHeader header = (DrawerHeader) getItem(position);
            HeaderHolder holder = (HeaderHolder) v.getTag();
            if (header != null) {
                if ((int) getItemId(position) == HEADER_CONNECTED_SERVER && mProvider.isConnected()) {
                    holder.title.setText(mProvider.getConnectedServerName());
                } else {
                    holder.title.setText(header.title);
                }
            }
        } else if (viewType == ITEM_TYPE) {
            DrawerItem item = (DrawerItem) getItem(position);
            ItemHolder holder = (ItemHolder) v.getTag();
            if (item != null) {
                holder.title.setText(item.title);
                holder.icon.setImageResource(item.icon);

                boolean enabled = isEnabled(position);

                int textColor = holder.title.getCurrentTextColor();
                textColor &= 0x00FFFFFF;
                textColor |= enabled ? 0xFF000000 : 0x55000000;
                holder.title.setTextColor(textColor);
                Drawable d = holder.icon.getDrawable();
                if (d != null) {
                    d.mutate().setColorFilter(textColor, PorterDuff.Mode.MULTIPLY);
                }
            }
        }

        return v;
    }

    @Override
    public long getItemId(int position) {
        DrawerRow row = getItem(position);
        return row != null ? row.id : -1L;
    }

    public DrawerRow getItemWithId(int id) {
        for (int x = 0; x < getCount(); x++) {
            DrawerRow row = getItem(x);
            if (row != null && row.id == id) return row;
        }
        return null;
    }

    @Override
    public boolean isEnabled(int position) {
        int viewType = getItemViewType(position);
        if (viewType == ITEM_TYPE) {
            switch ((int) getItemId(position)) {
                case ITEM_SERVER:
                case ITEM_INFO:
                    return mProvider.isConnected();
                default:
                    return true;
            }
        }
        return false; // Default false for headers
    }

    @Override
    public int getItemViewType(int position) {
        Object item = getItem(position);
        if (item instanceof DrawerHeader)
            return HEADER_TYPE;
        return ITEM_TYPE;
    }

    @Override
    public int getViewTypeCount() {
        return 2;
    }

    private static final class HeaderHolder {
        final TextView title;

        HeaderHolder(View v) {
            title = v.findViewById(R.id.drawer_header_title);
        }
    }

    private static final class ItemHolder {
        final TextView title;
        final ImageView icon;

        ItemHolder(View v) {
            title = v.findViewById(R.id.drawer_item_title);
            icon = v.findViewById(R.id.drawer_item_icon);
        }
    }
}
