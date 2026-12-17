/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * Pure-Rust-backed PKCS#12 keystore decoder/encoder and self-signed X.509 certificate generator.
 * Replaces SpongyCastle while maintaining compatibility with legacy BER/3DES/RC2, desktop KeyBag,
 * and modern PBES2/AES-256 PKCS#12 bundles.
 */
public final class Pkcs12CertStore {
    private static final String DEFAULT_CN = "Humla Client";
    private static final String DEFAULT_FRIENDLY_NAME = "Humla Key";
    private static final int YEARS_VALID = 20;

    public static final class DecodedIdentity {
        public final PrivateKey privateKey;
        public final X509Certificate[] certificateChain;

        public DecodedIdentity(PrivateKey privateKey, X509Certificate[] certificateChain) {
            this.privateKey = privateKey;
            this.certificateChain = certificateChain;
        }
    }

    public static final class WrongPasswordException extends IOException {
        private static final long serialVersionUID = 1L;

        public WrongPasswordException(String message) {
            super(message);
        }
    }

    private Pkcs12CertStore() {
    }

    public static DecodedIdentity decode(byte[] p12Bytes, String password) throws IOException {
        if (p12Bytes == null || p12Bytes.length == 0) {
            throw new IOException("Empty PKCS12 certificate blob");
        }
        if (!Pkcs12CertNative.isAvailable()) {
            throw new IOException("Native PKCS12 engine unavailable");
        }
        int[] status = new int[] { Pkcs12CertNative.STATUS_INVALID_FORMAT };
        Object[] raw = Pkcs12CertNative.decodePkcs12(p12Bytes, password != null ? password : "", status);
        if (raw == null || raw.length < 3) {
            if (status[0] == Pkcs12CertNative.STATUS_WRONG_PASSWORD) {
                throw new WrongPasswordException("PKCS12 MAC invalid - wrong password or corrupted file");
            }
            if (status[0] == Pkcs12CertNative.STATUS_UNSUPPORTED_ALGORITHM) {
                throw new IOException("Unsupported cryptographic algorithm in PKCS12 certificate");
            }
            throw new IOException("Invalid PKCS12 certificate store");
        }

        String keyAlg = (String) raw[0];
        byte[] pkcs8Der = (byte[]) raw[1];
        PrivateKey privateKey;
        try {
            KeyFactory kf = KeyFactory.getInstance(keyAlg);
            privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8Der));
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to construct PKCS8 private key (" + keyAlg + ")", e);
        } finally {
            Arrays.fill(pkcs8Der, (byte) 0);
        }

        X509Certificate[] chain = new X509Certificate[raw.length - 2];
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (int i = 0; i < chain.length; i++) {
                byte[] certDer = (byte[]) raw[i + 2];
                chain[i] = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
            }
        } catch (CertificateException e) {
            throw new IOException("Failed to decode X.509 certificate in PKCS12 store", e);
        }
        return new DecodedIdentity(privateKey, chain);
    }

    public static byte[] encode(PrivateKey privateKey, X509Certificate[] chain,
                                String friendlyName, String password) throws IOException {
        if (privateKey == null || chain == null || chain.length == 0) {
            throw new IOException("Private key and certificate chain are required");
        }
        if (!Pkcs12CertNative.isAvailable()) {
            throw new IOException("Native PKCS12 engine unavailable");
        }
        byte[] pkcs8Der = privateKey.getEncoded();
        if (pkcs8Der == null || pkcs8Der.length == 0) {
            throw new IOException("Private key encoding unavailable");
        }
        try {
            byte[][] chainDer = new byte[chain.length][];
            try {
                for (int i = 0; i < chain.length; i++) {
                    if (chain[i] == null) {
                        throw new IOException("Null certificate in chain at index " + i);
                    }
                    chainDer[i] = chain[i].getEncoded();
                }
            } catch (CertificateEncodingException e) {
                throw new IOException("Failed to encode X.509 certificate", e);
            }
            byte[] encoded = Pkcs12CertNative.encodePkcs12(pkcs8Der, chainDer, friendlyName, password);
            if (encoded == null) {
                throw new IOException("Failed to encode PKCS12 certificate store");
            }
            return encoded;
        } finally {
            Arrays.fill(pkcs8Der, (byte) 0);
        }
    }

    public static X509Certificate generateSelfSignedPkcs12(OutputStream output)
            throws GeneralSecurityException, IOException {
        if (output == null) {
            throw new IOException("OutputStream must not be null");
        }
        if (!Pkcs12CertNative.isAvailable()) {
            throw new IOException("Native certificate generator unavailable");
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        KeyPair keyPair = generator.generateKeyPair();

        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        long notBeforeSec = cal.getTimeInMillis() / 1000L;
        cal.add(Calendar.YEAR, YEARS_VALID);
        long notAfterSec = cal.getTimeInMillis() / 1000L;

        byte[] spkiDer = keyPair.getPublic().getEncoded();
        byte[] tbsDer = Pkcs12CertNative.buildX509Tbs(DEFAULT_CN, 1L, notBeforeSec, notAfterSec, spkiDer);
        if (tbsDer == null) {
            throw new IOException("Failed to encode X.509 TBSCertificate");
        }

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(tbsDer);
        byte[] signature = signer.sign();

        byte[] certDer = Pkcs12CertNative.assembleX509Cert(tbsDer, signature);
        if (certDer == null) {
            throw new IOException("Failed to assemble X.509 certificate DER");
        }

        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
        byte[] p12Bytes = encode(keyPair.getPrivate(), new X509Certificate[] { certificate },
                DEFAULT_FRIENDLY_NAME, "");
        output.write(p12Bytes);
        output.flush();
        return certificate;
    }
}
