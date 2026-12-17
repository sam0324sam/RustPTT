/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.test;

import junit.framework.TestCase;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;

import se.lublin.humla.net.HumlaCertificateGenerator;
import se.lublin.humla.net.HumlaSSLSocketFactory;
import se.lublin.humla.net.Pkcs12CertNative;
import se.lublin.humla.net.Pkcs12CertStore;

public class Pkcs12CertStoreTest extends TestCase {
    private static byte[] readFixture(String name) throws IOException {
        try (InputStream is = Pkcs12CertStoreTest.class.getResourceAsStream("/fixtures/" + name)) {
            assertNotNull("Missing test fixture: " + name, is);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public void testNativeEngineLoaded() {
        assertTrue("libmumla_native must be loaded in JVM unit tests", Pkcs12CertNative.isAvailable());
    }

    public void testGenerateSelfSignedAndJdkInteroperability() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        X509Certificate generatedCert = HumlaCertificateGenerator.generateCertificate(baos);
        byte[] p12 = baos.toByteArray();
        assertTrue(p12.length > 0);
        assertEquals("CN=Humla Client", generatedCert.getSubjectX500Principal().getName());
        generatedCert.verify(generatedCert.getPublicKey());

        // 1. Decode via Rust
        Pkcs12CertStore.DecodedIdentity decoded = Pkcs12CertStore.decode(p12, "");
        assertEquals("RSA", decoded.privateKey.getAlgorithm());
        assertEquals(1, decoded.certificateChain.length);
        assertTrue(Arrays.equals(generatedCert.getEncoded(), decoded.certificateChain[0].getEncoded()));

        // 2. Decode via JDK SunJSSE/PKCS12 KeyStore
        KeyStore jdkKs = KeyStore.getInstance("PKCS12");
        jdkKs.load(new ByteArrayInputStream(p12), new char[0]);
        PrivateKey jdkKey = (PrivateKey) jdkKs.getKey("Humla Key", new char[0]);
        assertNotNull(jdkKey);
        Certificate jdkCert = jdkKs.getCertificate("Humla Key");
        assertNotNull(jdkCert);
        assertTrue(Arrays.equals(decoded.privateKey.getEncoded(), jdkKey.getEncoded()));
        assertTrue(Arrays.equals(generatedCert.getEncoded(), jdkCert.getEncoded()));

        // 3. Re-encode using JDK KeyStore (with & without password) -> Rust decode
        for (String pw : new String[] { "", "jdk-pass-99" }) {
            ByteArrayOutputStream jdkOut = new ByteArrayOutputStream();
            KeyStore ksOut = KeyStore.getInstance("PKCS12");
            ksOut.load(null, null);
            ksOut.setKeyEntry("Humla Key", decoded.privateKey, pw.toCharArray(), decoded.certificateChain);
            ksOut.store(jdkOut, pw.toCharArray());

            Pkcs12CertStore.DecodedIdentity back = Pkcs12CertStore.decode(jdkOut.toByteArray(), pw);
            assertTrue(Arrays.equals(decoded.privateKey.getEncoded(), back.privateKey.getEncoded()));
            assertTrue(Arrays.equals(decoded.certificateChain[0].getEncoded(), back.certificateChain[0].getEncoded()));
        }

        // 4. HumlaSSLSocketFactory must initialize cleanly with Rust-decoded identity
        HumlaSSLSocketFactory factory = new HumlaSSLSocketFactory(
                decoded.privateKey, decoded.certificateChain, null, null, null);
        assertNotNull(factory);
    }

    public void testLegacySpongyCastleGoldenFixtures() throws Exception {
        byte[] emptyP12 = readFixture("legacy_spongycastle_empty.p12");
        Pkcs12CertStore.DecodedIdentity emptyId = Pkcs12CertStore.decode(emptyP12, "");
        assertEquals("RSA", emptyId.privateKey.getAlgorithm());
        assertEquals(1, emptyId.certificateChain.length);
        assertEquals("CN=Humla Client", emptyId.certificateChain[0].getSubjectX500Principal().getName());
        emptyId.certificateChain[0].verify(emptyId.certificateChain[0].getPublicKey());
        assertEquals(
                ((RSAPrivateCrtKey) emptyId.privateKey).getModulus(),
                ((RSAPublicKey) emptyId.certificateChain[0].getPublicKey()).getModulus());

        byte[] pwP12 = readFixture("legacy_spongycastle_password.p12");
        Pkcs12CertStore.DecodedIdentity pwId = Pkcs12CertStore.decode(pwP12, "mumla-test-pw");
        assertTrue(Arrays.equals(emptyId.privateKey.getEncoded(), pwId.privateKey.getEncoded()));
        assertTrue(Arrays.equals(emptyId.certificateChain[0].getEncoded(), pwId.certificateChain[0].getEncoded()));

        try {
            Pkcs12CertStore.decode(pwP12, "bad-password");
            fail("Expected WrongPasswordException");
        } catch (Pkcs12CertStore.WrongPasswordException expected) {
            // expected
        }
    }

    public void testCorruptedBlobThrowsIOExceptionNotWrongPassword() {
        byte[] garbage = "definitely-not-pkcs12".getBytes();
        try {
            Pkcs12CertStore.decode(garbage, "");
            fail("Expected IOException");
        } catch (Pkcs12CertStore.WrongPasswordException wrongType) {
            fail("Corrupted bytes must throw IOException, not WrongPasswordException");
        } catch (IOException expected) {
            // expected
        }
    }

    public void testUnencryptedMumbleDesktopKeyBag() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Pkcs12CertStore.generateSelfSignedPkcs12(baos);
        Pkcs12CertStore.DecodedIdentity id = Pkcs12CertStore.decode(baos.toByteArray(), "");
        byte[] p8 = id.privateKey.getEncoded();
        byte[] certDer = id.certificateChain[0].getEncoded();

        byte[] pfx = buildUnencryptedKeyBagP12(p8, certDer);
        Pkcs12CertStore.DecodedIdentity dec = Pkcs12CertStore.decode(pfx, "");
        assertTrue(Arrays.equals(p8, dec.privateKey.getEncoded()));
        assertTrue(Arrays.equals(certDer, dec.certificateChain[0].getEncoded()));
    }

    private static byte[] derTlv(int tag, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            body.write(p);
        }
        byte[] b = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = b.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len <= 0xFF) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(b);
        return out.toByteArray();
    }

    private static byte[] buildUnencryptedKeyBagP12(byte[] pkcs8Der, byte[] certDer) throws IOException {
        byte[] oidData = new byte[] { 0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x07, 0x01 };
        byte[] oidKeyBag = new byte[] { 0x06, 0x0B, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x0C, 0x0A, 0x01, 0x01 };
        byte[] oidCertBag = new byte[] { 0x06, 0x0B, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x0C, 0x0A, 0x01, 0x03 };
        byte[] oidX509 = new byte[] { 0x06, 0x0A, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x09, 0x16, 0x01 };

        byte[] keyBag = derTlv(0x30, oidKeyBag, derTlv(0xA0, pkcs8Der));
        byte[] cBagInner = derTlv(0x30, oidX509, derTlv(0xA0, derTlv(0x04, certDer)));
        byte[] certBag = derTlv(0x30, oidCertBag, derTlv(0xA0, cBagInner));
        byte[] safe = derTlv(0x30, keyBag, certBag);
        byte[] ci = derTlv(0x30, oidData, derTlv(0xA0, derTlv(0x04, safe)));
        byte[] authSafe = derTlv(0x30, ci);
        byte[] authCi = derTlv(0x30, oidData, derTlv(0xA0, derTlv(0x04, authSafe)));
        byte[] ver3 = new byte[] { 0x02, 0x01, 0x03 };
        return derTlv(0x30, ver3, authCi);
    }
}
