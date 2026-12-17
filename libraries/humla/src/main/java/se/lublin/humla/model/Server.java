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

package se.lublin.humla.model;

import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;
import android.util.Patterns;

import org.minidns.hla.ResolverApi;
import org.minidns.hla.SrvResolverResult;
import org.minidns.record.SRV;
import org.minidns.util.SrvUtil;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import se.lublin.humla.Constants;

public class Server implements Parcelable {
    private static final String TAG = Server.class.getName();
    private static final long SRV_RESOLVE_TIMEOUT_MS = 3_000L;

    private long mId;
    private String mName;
    private String mHost;
    private int mPort;
    private String mUsername;
    private String mPassword;

    private volatile String mResolvedHost = null;
    private volatile int mResolvedPort;

    public static final Parcelable.Creator<Server> CREATOR = new Parcelable.Creator<Server>() {

        @Override
        public Server createFromParcel(Parcel parcel) {
            return new Server(parcel);
        }

        @Override
        public Server[] newArray(int i) {
            return new Server[i];
        }
    };

    public Server(long id, String name, String host, int port, String username, String password) {
        mId = id;
        mName = name;
        mHost = host;
        mPort = port;
        mUsername = username;
        mPassword = password;
        mResolvedHost = null;
    }

    private Server(Parcel in) {
        readFromParcel(in);
    }

    @Override
    public void writeToParcel(Parcel parcel, int i) {
        parcel.writeLong(mId);
        parcel.writeString(mName);
        parcel.writeString(mHost);
        parcel.writeInt(mPort);
        parcel.writeString(mUsername);
        parcel.writeString(mPassword);
    }

    private void readFromParcel(Parcel in) {
        mId = in.readLong();
        mName = in.readString();
        mHost = in.readString();
        mPort = in.readInt();
        mUsername = in.readString();
        mPassword = in.readString();
        mResolvedHost = null;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public long getId() {
        return mId;
    }

    public void setId(long id) {
        mId = id;
    }

    /**
     * Returns a user-defined name for the server, or the host if the user-defined name is not set.
     * @return A user readable name for the server.
     */
    public String getName() {
        return (mName != null && mName.length() > 0) ? mName : mHost;
    }

    public void setName(String mName) {
        this.mName = mName;
    }

    public String getHost() {
        return mHost;
    }

    public void setHost(String mHost) {
        this.mHost = mHost;
        this.mResolvedHost = null;
    }

    public int getPort() {
        return mPort;
    }

    public void setPort(int mPort) {
        this.mPort = mPort;
        this.mResolvedHost = null;
    }

    public String getUsername() {
        return mUsername;
    }

    public void setUsername(String mUsername) {
        this.mUsername = mUsername;
    }

    public String getPassword() {
        return mPassword;
    }

    public void setPassword(String mPassword) {
        this.mPassword = mPassword;
    }

    /**
     * Returns whether or not the server is stored in a database.
     * @return true if the server's ID is in the database.
     */
    public boolean isSaved() {
        return mId != -1;
    }

    public String getSrvHost() {
        srvResolve();
        String resolved = mResolvedHost;
        return resolved != null ? resolved : mHost;
    }

    public int getSrvPort() {
        srvResolve();
        if (mResolvedHost != null) {
            return mResolvedPort;
        }
        return mPort != 0 ? mPort : Constants.DEFAULT_PORT;
    }

    private static boolean isOnMainThread() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && main == Looper.myLooper();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        // IPv4 literal
        if (Patterns.IP_ADDRESS.matcher(host).matches()) return true;
        // IPv6 literal (contains colon and only hex/colon/dot/brackets)
        if (host.indexOf(':') >= 0) {
            for (int i = 0; i < host.length(); i++) {
                char c = host.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                        || c == ':' || c == '.' || c == '[' || c == ']';
                if (!ok) return false;
            }
            return true;
        }
        return false;
    }

    private synchronized void srvResolve() {
        if (mResolvedHost != null) {
            return;
        }
        // if we have a port then don't bother with SRV
        if (mPort != 0) {
            mResolvedHost = mHost;
            mResolvedPort = mPort;
            return;
        }
        // skip also IP addresses
        if (isIpLiteral(mHost)) {
            mResolvedHost = mHost;
            mResolvedPort = Constants.DEFAULT_PORT;
            return;
        }
        // Never block the Android UI main thread on network DNS SRV queries (prevents ANR)
        if (isOnMainThread()) {
            Log.w(TAG, "Skipping blocking SRV lookup on main thread for " + mHost + "; using fallback until background resolve completes");
            return;
        }
        // set to our fallback values in case of no SRV or resolve fail
        final AtomicReference<String> srvHost = new AtomicReference<>(mHost);
        final AtomicInteger srvPort = new AtomicInteger(Constants.DEFAULT_PORT);
        try {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final String lookup = "_mumble._tcp." + srvHost.get();
                        SrvResolverResult res = ResolverApi.INSTANCE.resolveSrv(lookup);
                        if (!res.wasSuccessful()) {
                            Log.d(TAG, "resolveSrv " + lookup + ": " + res.getResponseCode());
                            return;
                        }
                        Set<SRV> answers = res.getAnswersOrEmptySet();
                        if (answers.isEmpty()) {
                            Log.d(TAG, "resolveSrv " + lookup + ": empty answer");
                            return;
                        }
                        List<SRV> srvs = SrvUtil.sortSrvRecords(answers);
                        for (SRV srv : srvs) {
                            Log.d(TAG, "resolved " + lookup + " SRV: " + srv.toString());
                            srvHost.set(srv.target.toString());
                            srvPort.set(srv.port);
                            return;
                        }
                    } catch (IOException | IllegalArgumentException e) {
                        // java.net.IDN.toASCII down in resolveSrv() happens to throw IAE
                        // https://github.com/MiniDNS/minidns/issues/104
                        Log.d(TAG, "exception in srvResolve: " + e);
                    }
                }
            }, "HumlaSrvResolve");
            t.setDaemon(true);
            t.start();
            t.join(SRV_RESOLVE_TIMEOUT_MS);
            if (t.isAlive()) {
                t.interrupt();
                Log.w(TAG, "SRV lookup timed out after " + SRV_RESOLVE_TIMEOUT_MS + "ms for " + mHost);
            }
        } catch (Exception e) {
            Log.d(TAG, "resolveSRV() " + e);
        }
        mResolvedHost = srvHost.get();
        mResolvedPort = srvPort.get();
    }
}
