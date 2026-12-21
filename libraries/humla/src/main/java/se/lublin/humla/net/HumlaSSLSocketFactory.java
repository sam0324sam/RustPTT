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

package se.lublin.humla.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Creates the TLS sockets for the server connection. No client certificate is sent (identity is
 * the server password and name) and the server certificate is accepted without asking.
 */
public class HumlaSSLSocketFactory {
    public static final int CONNECT_TIMEOUT_MS = 10_000;

    private final SSLContext mContext;

    public HumlaSSLSocketFactory() throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException {
        mContext = SSLContext.getInstance("TLS");
        mContext.init(null, new TrustManager[] { new AcceptServerTrustManager() }, null);
    }

    /**
     * Creates a new SSLSocket that runs through a SOCKS5 proxy to reach its destination.
     */
    public SSLSocket createTorSocket(String host, int port, String proxyHost, int proxyPort) throws IOException {
        Proxy proxy = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(proxyHost, proxyPort));
        Socket socket = new Socket(proxy);
        socket.connect(InetSocketAddress.createUnresolved(host, port), CONNECT_TIMEOUT_MS);
        return (SSLSocket) mContext.getSocketFactory().createSocket(socket, host, port, true);
    }

    public SSLSocket createSocket(String host, int port) throws IOException {
        InetAddress address = InetAddress.getByName(host);
        Socket rawSocket = new Socket();
        rawSocket.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
        return (SSLSocket) mContext.getSocketFactory().createSocket(rawSocket, host, port, true);
    }

    /**
     * Accepts any server certificate. RustPTT servers use self-signed certificates and users
     * identify with the server password instead, so the connection stays encrypted without
     * ever asking the user to trust a certificate (like commercial PoC radios).
     */
    private static final class AcceptServerTrustManager implements X509TrustManager {
        private final X509TrustManager mDefaultTrustManager;

        AcceptServerTrustManager() throws NoSuchAlgorithmException, KeyStoreException {
            TrustManagerFactory dmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            dmf.init((KeyStore) null);
            mDefaultTrustManager = (X509TrustManager) dmf.getTrustManagers()[0];
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            mDefaultTrustManager.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return mDefaultTrustManager.getAcceptedIssuers();
        }
    }
}
