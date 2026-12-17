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

package se.lublin.humla.protocol;

import java.util.Arrays;

import se.lublin.humla.net.HumlaUDPMessageType;

/**
 * Created by andrew on 21/01/14.
 */

public interface HumlaUDPMessageListener {

    public void messageUDPPing(byte[] data);
    public void messageVoiceData(byte[] data, HumlaUDPMessageType messageType);

    default void messageVoiceData(byte[] data, int length, HumlaUDPMessageType messageType) {
        messageVoiceData(length == data.length ? data : Arrays.copyOf(data, length), messageType);
    }

    public static class Stub implements HumlaUDPMessageListener {

        public void messageUDPPing(byte[] data) {}
        public void messageVoiceData(byte[] data, HumlaUDPMessageType messageType) {}
        @Override
        public void messageVoiceData(byte[] data, int length, HumlaUDPMessageType messageType) {}
    }
}