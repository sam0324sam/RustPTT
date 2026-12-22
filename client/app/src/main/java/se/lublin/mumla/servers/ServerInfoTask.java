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
import android.os.AsyncTask;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;

import se.lublin.humla.model.Server;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.telemetry.TelemetryCodes;

/**
 * Pings the requested server and returns a ServerInfoResponse.
 * Will return a 'dummy' ServerInfoResponse in the case of failure.
 * @author morlunk
 */
public class ServerInfoTask extends AsyncTask<Server, Void, ServerInfoResponse> {
    private static final String TAG = ServerInfoTask.class.getName();

    private final Context mAppContext;
    private Server server;

    public ServerInfoTask() {
        mAppContext = null;
    }

    public ServerInfoTask(Context context) {
        mAppContext = context != null ? context.getApplicationContext() : null;
    }

    @Override
    protected ServerInfoResponse doInBackground(Server... params) {
        if (params == null || params.length == 0 || params[0] == null) {
            return new ServerInfoResponse();
        }
        server = params[0];
        try (DatagramSocket socket = new DatagramSocket()) {
            // Create ping message
            ByteBuffer buffer = ByteBuffer.allocate(12);
            buffer.putInt(0); // Request type
            buffer.putLong(server.getId()); // Identifier
            DatagramPacket requestPacket = new DatagramPacket(buffer.array(), 12,
                    InetAddress.getByName(server.getHost()), server.getEffectivePort());

            // Send packet and wait for response
            socket.setSoTimeout(1000);
            socket.setReceiveBufferSize(1024);

            long startTime = System.nanoTime();

            socket.send(requestPacket);

            byte[] responseBuffer = new byte[24];
            DatagramPacket responsePacket = new DatagramPacket(responseBuffer, responseBuffer.length);
            socket.receive(responsePacket);

            int latencyInMs = (int) ((System.nanoTime() - startTime) / 1000000L);

            ServerInfoResponse response = new ServerInfoResponse(server, responseBuffer, latencyInMs);

            Log.d(TAG, "Server version: " + response.getVersionString()
                    + " Users: " + response.getCurrentUsers() + "/" + response.getMaximumUsers());

            return response;

        } catch (SocketTimeoutException e) {
            if (mAppContext != null) {
                TelemetryStore.getInstance(mAppContext).recordEvent(TelemetryCodes.UI_SERVER_INFO_FAILED, 1, 0);
            }
        } catch (Exception e) {
            Log.d(TAG, "Server ping failed for " + server.getHost() + ": " + e.getMessage());
            if (mAppContext != null) {
                TelemetryStore.getInstance(mAppContext).recordEvent(TelemetryCodes.UI_SERVER_INFO_FAILED, 2, 0);
            }
        }

        return new ServerInfoResponse(); // Return dummy in case of failure
    }
}
