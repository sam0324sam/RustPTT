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

import android.util.Log;

import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

public class HumlaSSLSocketFactory {
    private static final String TAG = HumlaSSLSocketFactory.class.getName();
    public static final int CONNECT_TIMEOUT_MS = 10_000;

    private SSLContext mContext;
    private HumlaTrustManagerWrapper mTrustWrapper;

    public HumlaSSLSocketFactory(KeyStore keystore, String keystorePassword, String trustStorePath, String trustStorePassword, String trustStoreFormat) throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException, UnrecoverableKeyException, NoSuchProviderException, IOException, CertificateException {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("X509");
        kmf.init(keystore, keystorePassword != null ? keystorePassword.toCharArray() : new char[0]);
        initSslContext(kmf.getKeyManagers(), trustStorePath, trustStorePassword, trustStoreFormat);
    }

    public HumlaSSLSocketFactory(PrivateKey privateKey, X509Certificate[] certChain,
                                 String trustStorePath, String trustStorePassword, String trustStoreFormat)
            throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException,
            NoSuchProviderException, IOException, CertificateException {
        KeyManager[] keyManagers = null;
        if (privateKey != null && certChain != null && certChain.length > 0) {
            keyManagers = new KeyManager[] { new SingleCertX509KeyManager(privateKey, certChain) };
        }
        initSslContext(keyManagers, trustStorePath, trustStorePassword, trustStoreFormat);
    }

    private void initSslContext(KeyManager[] keyManagers, String trustStorePath,
                                String trustStorePassword, String trustStoreFormat)
            throws NoSuchAlgorithmException, KeyManagementException, KeyStoreException,
            IOException, CertificateException {
        mContext = SSLContext.getInstance("TLS");

        if (trustStorePath != null) {
            KeyStore trustStore = KeyStore.getInstance(trustStoreFormat);
            char[] passwordChars = trustStorePassword != null ? trustStorePassword.toCharArray() : new char[0];
            try (FileInputStream fis = new FileInputStream(trustStorePath)) {
                trustStore.load(fis, passwordChars);
            }

            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trustStore);
            mTrustWrapper = new HumlaTrustManagerWrapper((X509TrustManager) tmf.getTrustManagers()[0]);
            Log.i(TAG, "Using custom trust store " + trustStorePath + " with system trust store");
        } else {
            mTrustWrapper = new HumlaTrustManagerWrapper(null);
            Log.i(TAG, "Using system trust store");
        }

        mContext.init(keyManagers, new TrustManager[] { mTrustWrapper }, null);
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
     * Gets the certificate chain of the remote host.
     * @return The remote server's certificate chain, or null if a connection has not reached handshake yet.
     */
    public X509Certificate[] getServerChain() {
        return mTrustWrapper.getServerChain();
    }

    private static final class SingleCertX509KeyManager extends X509ExtendedKeyManager {
        private static final String ALIAS = "humla-client";
        private final PrivateKey mPrivateKey;
        private final X509Certificate[] mChain;
        private final String mKeyAlgorithm;

        SingleCertX509KeyManager(PrivateKey privateKey, X509Certificate[] certChain) {
            mPrivateKey = privateKey;
            mChain = certChain.clone();
            String alg = privateKey.getAlgorithm();
            mKeyAlgorithm = alg != null ? alg.toUpperCase(Locale.US) : "";
        }

        private static String normalizeKeyType(String keyType) {
            if (keyType == null) {
                return "";
            }
            String upper = keyType.toUpperCase(Locale.US);
            if ("EC_EC".equals(upper) || "EC_RSA".equals(upper)) {
                return "EC";
            }
            return upper;
        }

        private boolean matchesKeyType(String keyType) {
            if (mKeyAlgorithm.isEmpty()) {
                return true;
            }
            return mKeyAlgorithm.equals(normalizeKeyType(keyType));
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return matchesKeyType(keyType) ? new String[] { ALIAS } : null;
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            if (keyType == null || keyType.length == 0) {
                return ALIAS;
            }
            for (String type : keyType) {
                if (matchesKeyType(type)) {
                    return ALIAS;
                }
            }
            return null;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
            return chooseClientAlias(keyType, issuers, null);
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            return null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? mChain.clone() : null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return ALIAS.equals(alias) ? mPrivateKey : null;
        }
    }

    /**
     * Wraps around a custom trust manager and stores the certificate chains that did not validate.
     * We can then send the chain to the user for manual validation.
     */
    private static class HumlaTrustManagerWrapper implements X509TrustManager {

        private X509TrustManager mDefaultTrustManager;
        private X509TrustManager mTrustManager;
        private X509Certificate[] mServerChain;

        public HumlaTrustManagerWrapper(X509TrustManager trustManager) throws NoSuchAlgorithmException, KeyStoreException {
            TrustManagerFactory dmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            dmf.init((KeyStore) null);
            mDefaultTrustManager = (X509TrustManager) dmf.getTrustManagers()[0];
            mTrustManager = trustManager;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                mDefaultTrustManager.checkClientTrusted(chain, authType);
            } catch (CertificateException e) {
                if(mTrustManager != null) mTrustManager.checkClientTrusted(chain, authType);
                else throw e;
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            mServerChain = chain;
            try {
                mDefaultTrustManager.checkServerTrusted(chain, authType);
            } catch (CertificateException e) {
                if(mTrustManager != null) mTrustManager.checkServerTrusted(chain, authType);
                else throw e;
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return mDefaultTrustManager.getAcceptedIssuers();
        }

        public X509Certificate[] getServerChain() {
            return mServerChain;
        }
    }
}
