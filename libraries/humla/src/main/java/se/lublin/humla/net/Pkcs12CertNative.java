/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

/**
 * JNI bridge to the Rust {@code mumla-cert} module compiled into {@code libmumla_native.so}.
 */
public final class Pkcs12CertNative {
    public static final int STATUS_OK = 0;
    public static final int STATUS_WRONG_PASSWORD = 1;
    public static final int STATUS_INVALID_FORMAT = 2;
    public static final int STATUS_UNSUPPORTED_ALGORITHM = 3;

    private Pkcs12CertNative() {
    }

    public static boolean isAvailable() {
        return OcbAes128Native.isAvailable();
    }

    public static byte[] buildX509Tbs(String commonName, long serial, long notBeforeEpochSec,
                                      long notAfterEpochSec, byte[] spkiDer) {
        if (!isAvailable() || commonName == null || spkiDer == null) {
            return null;
        }
        return nativeBuildX509Tbs(commonName, serial, notBeforeEpochSec, notAfterEpochSec, spkiDer);
    }

    public static byte[] assembleX509Cert(byte[] tbsDer, byte[] signature) {
        if (!isAvailable() || tbsDer == null || signature == null) {
            return null;
        }
        return nativeAssembleX509Cert(tbsDer, signature);
    }

    public static byte[] encodePkcs12(byte[] pkcs8Der, byte[][] certChain,
                                      String friendlyName, String password) {
        if (!isAvailable() || pkcs8Der == null || certChain == null) {
            return null;
        }
        return nativeEncodePkcs12(pkcs8Der, certChain,
                friendlyName != null ? friendlyName : "",
                password != null ? password : "");
    }

    public static Object[] decodePkcs12(byte[] p12Bytes, String password, int[] outStatus) {
        if (!isAvailable() || p12Bytes == null || outStatus == null || outStatus.length == 0) {
            return null;
        }
        return nativeDecodePkcs12(p12Bytes, password != null ? password : "", outStatus);
    }

    private static native byte[] nativeBuildX509Tbs(String commonName, long serial,
                                                      long notBeforeEpochSec, long notAfterEpochSec,
                                                      byte[] spkiDer);

    private static native byte[] nativeAssembleX509Cert(byte[] tbsDer, byte[] signature);

    private static native byte[] nativeEncodePkcs12(byte[] pkcs8Der, byte[][] certChain,
                                                      String friendlyName, String password);

    private static native Object[] nativeDecodePkcs12(byte[] p12Bytes, String password, int[] outStatus);
}
