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

package se.lublin.mumla.util;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.model.IChannel;

/**
 * Tools for dealing with the recursive user-channel hierarchy.
 */
public class ModelUtils {
    /**
     * Flattens the channel hierarchy, returning a list of channels in hierarchical order.
     * @param channel The root channel to flatten from.
     * @return A list of channels.
     */
    public static List<IChannel> getChannelList(IChannel channel) {
        List<IChannel> channels = new ArrayList<>();
        if (channel != null) {
            getChannelList(channel, channels);
        }
        return channels;
    }

    private static void getChannelList(IChannel channel, List<IChannel> channels) {
        channels.add(channel);
        List<? extends IChannel> subchannels = channel.getSubchannels();
        if (subchannels == null) {
            return;
        }
        for (IChannel subc : subchannels) {
            if (subc != null) {
                getChannelList(subc, channels);
            }
        }
    }
}
