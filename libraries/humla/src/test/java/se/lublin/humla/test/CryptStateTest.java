package se.lublin.humla.test;

import junit.framework.TestCase;

import java.io.File;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import se.lublin.humla.net.LegacyCryptState;
import se.lublin.humla.net.OcbAes128Core;
import se.lublin.humla.net.OcbAes128Native;

/**
 * Unit tests for {@link LegacyCryptState} OCB-AES128 encryption, decryption,
 * Rust fast-JNI equivalence with Java JCA and {@link OcbAes128Core},
 * out-of-order replay detection, unsigned-byte loss accounting, resync, and TX/RX concurrency.
 */
public class CryptStateTest extends TestCase {

    private static byte[] makeBytes(int len, int seed) {
        byte[] b = new byte[len];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static int[] toUnsignedInts(byte[] src) {
        int[] out = new int[src.length];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i] & 0xFF;
        }
        return out;
    }

    private static byte[] toByteSlice(int[] src, int offset, int len) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) src[offset + i];
        }
        return out;
    }

    private static void initPair(LegacyCryptState client, LegacyCryptState server, byte[] key, byte[] clientNonce, byte[] serverNonce) throws Exception {
        client.setKeys(key, clientNonce, serverNonce);
        server.setKeys(key, serverNonce, clientNonce);
    }

    private static boolean hasRustLibraryOnPath() {
        String libPath = System.getProperty("java.library.path", "");
        if (libPath.isEmpty()) {
            return false;
        }
        String mapped = System.mapLibraryName("ocb_aes128_rs");
        for (String dir : libPath.split(File.pathSeparator)) {
            if (!dir.isEmpty() && new File(dir, mapped).isFile()) {
                return true;
            }
        }
        return false;
    }

    public void testNativeRustLibraryLoadedInJvmTests() throws Exception {
        if (!hasRustLibraryOnPath()) {
            return;
        }
        assertTrue("Expected OcbAes128Native to load when java.library.path contains native library",
                OcbAes128Native.isAvailable());
        LegacyCryptState cs = new LegacyCryptState(true);
        try {
            cs.setKeys(makeBytes(16, 501), makeBytes(16, 502), makeBytes(16, 503));
            assertTrue("LegacyCryptState should enable native Rust backend", cs.isNativeEnabled());
        } finally {
            cs.close();
        }
    }

    public void testThreeWayBitExactEquivalence() throws Exception {
        byte[] key = makeBytes(16, 701);
        byte[] nonce = makeBytes(16, 702);
        // Ensure high bits 0x80..0xFF are exercised in key and nonce
        key[0] = (byte) 0x80;
        key[15] = (byte) 0xFF;
        nonce[0] = (byte) 0xFE;
        nonce[15] = (byte) 0x81;

        LegacyCryptState javaState = new LegacyCryptState(false);
        LegacyCryptState rustState = new LegacyCryptState(true);
        javaState.setKeys(key, nonce, nonce);
        rustState.setKeys(key, nonce, nonce);

        try {
            int[] lengths = {0, 1, 5, 15, 16, 17, 31, 32, 33, 64, 128, 512};
            for (int len : lengths) {
                byte[] plain = makeBytes(len, 800 + len);
                if (len > 0) {
                    plain[0] = (byte) 0xFF;
                    plain[len - 1] = (byte) 0x80;
                }

                // 1. Pure Java FIPS-197 reference
                int[] refEncOut = OcbAes128Core.ocbEncrypt(
                        toUnsignedInts(key), toUnsignedInts(nonce), toUnsignedInts(plain));
                byte[] refCipher = toByteSlice(refEncOut, 0, len);
                byte[] refTag = toByteSlice(refEncOut, len, LegacyCryptState.AES_BLOCK_SIZE);

                // 2. Java JCA LegacyCryptState
                byte[] javaCipher = new byte[len];
                byte[] javaTag = new byte[LegacyCryptState.AES_BLOCK_SIZE];
                javaState.ocbEncrypt(plain, javaCipher, len, nonce, javaTag);
                assertTrue("JCA cipher mismatch vs OcbAes128Core at len=" + len,
                        Arrays.equals(refCipher, javaCipher));
                assertTrue("JCA tag mismatch vs OcbAes128Core at len=" + len,
                        Arrays.equals(refTag, javaTag));

                // 3. Rust fast-JNI LegacyCryptState (or fallback if native not present)
                byte[] rustCipher = new byte[len];
                byte[] rustTag = new byte[LegacyCryptState.AES_BLOCK_SIZE];
                rustState.ocbEncrypt(plain, rustCipher, len, nonce, rustTag);
                assertTrue("Rust cipher mismatch vs OcbAes128Core at len=" + len,
                        Arrays.equals(refCipher, rustCipher));
                assertTrue("Rust tag mismatch vs OcbAes128Core at len=" + len,
                        Arrays.equals(refTag, rustTag));

                // 4. Three-way decrypt equivalence
                int[] refDecOut = OcbAes128Core.ocbDecrypt(
                        toUnsignedInts(key), toUnsignedInts(nonce), toUnsignedInts(refCipher));
                byte[] refPlain = toByteSlice(refDecOut, 0, len);
                byte[] refDecTag = toByteSlice(refDecOut, len, LegacyCryptState.AES_BLOCK_SIZE);
                assertTrue(Arrays.equals(plain, refPlain));
                assertTrue(Arrays.equals(refTag, refDecTag));

                byte[] javaPlain = new byte[len];
                byte[] javaDecTag = new byte[LegacyCryptState.AES_BLOCK_SIZE];
                javaState.ocbDecrypt(refCipher, javaPlain, nonce, javaDecTag);
                assertTrue(Arrays.equals(plain, javaPlain));
                assertTrue(Arrays.equals(refTag, javaDecTag));

                byte[] rustPlain = new byte[len];
                byte[] rustDecTag = new byte[LegacyCryptState.AES_BLOCK_SIZE];
                rustState.ocbDecrypt(refCipher, rustPlain, nonce, rustDecTag);
                assertTrue(Arrays.equals(plain, rustPlain));
                assertTrue(Arrays.equals(refTag, rustDecTag));
            }

            // 5. Full packet-level Rust <-> Java cross-decryption
            byte[] cNonce = makeBytes(16, 710);
            byte[] sNonce = makeBytes(16, 711);
            LegacyCryptState rustClient = new LegacyCryptState(true);
            LegacyCryptState javaServer = new LegacyCryptState(false);
            LegacyCryptState javaClient = new LegacyCryptState(false);
            LegacyCryptState rustServer = new LegacyCryptState(true);
            initPair(rustClient, javaServer, key, cNonce, sNonce);
            initPair(javaClient, rustServer, key, cNonce, sNonce);
            try {
                for (int len : lengths) {
                    byte[] msg = makeBytes(len, 900 + len);
                    byte[] encFromRust = rustClient.encrypt(msg, msg.length);
                    byte[] decByJava = javaServer.decrypt(encFromRust, encFromRust.length);
                    assertNotNull("Java failed to decrypt Rust packet at len=" + len, decByJava);
                    assertTrue(Arrays.equals(msg, decByJava));

                    byte[] encFromJava = javaClient.encrypt(msg, msg.length);
                    byte[] decByRust = rustServer.decrypt(encFromJava, encFromJava.length);
                    assertNotNull("Rust failed to decrypt Java packet at len=" + len, decByRust);
                    assertTrue(Arrays.equals(msg, decByRust));
                }
            } finally {
                rustClient.close();
                javaServer.close();
                javaClient.close();
                rustServer.close();
            }
        } finally {
            javaState.close();
            rustState.close();
        }
    }

    public void testRekeyAndCloseLifecycle() throws Exception {
        LegacyCryptState client = new LegacyCryptState(true);
        LegacyCryptState server = new LegacyCryptState(true);
        byte[] k1 = makeBytes(16, 1101);
        byte[] k2 = makeBytes(16, 1102);
        byte[] ivA = makeBytes(16, 1103);
        byte[] ivB = makeBytes(16, 1104);

        try {
            initPair(client, server, k1, ivA, ivB);
            assertTrue(client.isValid());
            byte[] p1 = "first-key".getBytes();
            byte[] e1 = client.encrypt(p1, p1.length);
            assertTrue(Arrays.equals(p1, server.decrypt(e1, e1.length)));

            // Rekey directly without closing first
            initPair(client, server, k2, ivB, ivA);
            assertNull("Old key ciphertext must be rejected after rekey", server.decrypt(e1, e1.length));
            byte[] p2 = "second-key".getBytes();
            byte[] e2 = client.encrypt(p2, p2.length);
            assertTrue(Arrays.equals(p2, server.decrypt(e2, e2.length)));

            // Close (idempotent) then re-initialize
            client.close();
            client.close();
            assertFalse(client.isValid());
            assertFalse(client.isNativeEnabled());
            assertNull(client.decrypt(e2, e2.length));

            client.setKeys(k2, ivB, ivA);
            server.setKeys(k2, ivA, ivB);
            assertTrue(client.isValid());
            byte[] p3 = "reinitialized".getBytes();
            byte[] e3 = client.encrypt(p3, p3.length);
            assertTrue(Arrays.equals(p3, server.decrypt(e3, e3.length)));
        } finally {
            client.close();
            server.close();
        }
    }

    public void testRustVsJavaThroughputBenchmark() throws Exception {
        if (!OcbAes128Native.isAvailable()) {
            return;
        }
        byte[] key = makeBytes(16, 1201);
        byte[] cNonce = makeBytes(16, 1202);
        byte[] sNonce = makeBytes(16, 1203);

        for (int payloadLen : new int[] {128, 512}) {
            byte[] plain = makeBytes(payloadLen, 1300 + payloadLen);

            LegacyCryptState javaTx = new LegacyCryptState(false);
            LegacyCryptState javaRx = new LegacyCryptState(false);
            initPair(javaTx, javaRx, key, cNonce, sNonce);

            LegacyCryptState rustTx = new LegacyCryptState(true);
            LegacyCryptState rustRx = new LegacyCryptState(true);
            initPair(rustTx, rustRx, key, cNonce, sNonce);

            try {
                assertTrue(rustTx.isNativeEnabled());
                assertFalse(javaTx.isNativeEnabled());

                final int warmup = 2000;
                final int iters = 10000;
                for (int i = 0; i < warmup; i++) {
                    byte[] ej = javaTx.encrypt(plain, plain.length);
                    byte[] dj = javaRx.decrypt(ej, ej.length);
                    assertNotNull(dj);
                    byte[] er = rustTx.encrypt(plain, plain.length);
                    byte[] dr = rustRx.decrypt(er, er.length);
                    assertNotNull(dr);
                }

                long t0 = System.nanoTime();
                byte[] lastJava = null;
                for (int i = 0; i < iters; i++) {
                    byte[] enc = javaTx.encrypt(plain, plain.length);
                    lastJava = javaRx.decrypt(enc, enc.length);
                }
                long javaNs = System.nanoTime() - t0;
                assertTrue(Arrays.equals(plain, lastJava));

                long t1 = System.nanoTime();
                byte[] lastRust = null;
                for (int i = 0; i < iters; i++) {
                    byte[] enc = rustTx.encrypt(plain, plain.length);
                    lastRust = rustRx.decrypt(enc, enc.length);
                }
                long rustNs = System.nanoTime() - t1;
                assertTrue(Arrays.equals(plain, lastRust));

                double speedup = (double) javaNs / (double) Math.max(1L, rustNs);
                System.out.printf(
                        "[CryptStateBench] payload=%dB iters=%d | Java JCA=%.2f ms (%d ns/pair) | Rust fast-JNI=%.2f ms (%d ns/pair) | speedup=%.2fx%n",
                        payloadLen, iters,
                        javaNs / 1_000_000.0, javaNs / iters,
                        rustNs / 1_000_000.0, rustNs / iters,
                        speedup);
            } finally {
                javaTx.close();
                javaRx.close();
                rustTx.close();
                rustRx.close();
            }
        }
    }

    public void testEncryptDecryptRoundTripVariousLengths() throws Exception {
        LegacyCryptState client = new LegacyCryptState();
        LegacyCryptState server = new LegacyCryptState();
        initPair(client, server, makeBytes(16, 1), makeBytes(16, 2), makeBytes(16, 3));

        int[] lengths = {0, 1, 5, 15, 16, 17, 31, 32, 33, 64, 128, 512};
        for (int len : lengths) {
            byte[] plain = makeBytes(len, 100 + len);
            byte[] encrypted = client.encrypt(plain, plain.length);
            assertEquals("Encrypted length must be plain + 4", len + 4, encrypted.length);

            byte[] decrypted = server.decrypt(encrypted, encrypted.length);
            assertNotNull("Decryption failed for length " + len, decrypted);
            assertTrue("Decrypted bytes mismatch for length " + len, Arrays.equals(plain, decrypted));
        }

        assertEquals(lengths.length, server.getGood());
        assertEquals(0, server.getLate());
        assertEquals(0, server.getLost());
        assertEquals(0, server.getRxDecryptErrors());
    }

    /**
     * Regression test for L201 bug: decrypt history check must compare against mDecryptIV[1],
     * NOT mEncryptIV[0]. Previously, when receiver's TX counter mEncryptIV[0] happened to equal
     * the previous history byte (mDecryptIV[1] - 1), valid out-of-order / skipped packets were
     * falsely dropped as replays.
     */
    public void testOutOfOrderNotBlockedByEncryptIVCollision() throws Exception {
        LegacyCryptState sender = new LegacyCryptState();
        LegacyCryptState receiver = new LegacyCryptState();

        byte[] key = makeBytes(16, 42);
        byte[] senderIv = new byte[16];
        senderIv[0] = 0x10;
        senderIv[1] = 0x05;

        // Receiver's encrypt IV[0] starts at 0x04 — exactly equal to receiver's seeded history (div[1] - 1 = 0x04)!
        // Under the old L201 bug (comparing history == mEncryptIV[0]), ANY out-of-order packet would fail!
        byte[] receiverEncryptIv = new byte[16];
        receiverEncryptIv[0] = 0x04;

        sender.setKeys(key, senderIv, receiverEncryptIv);
        receiver.setKeys(key, receiverEncryptIv, senderIv);

        byte[] p1 = "packet-1".getBytes();
        byte[] p2 = "packet-2".getBytes();
        byte[] p3 = "packet-3".getBytes();

        byte[] e1 = sender.encrypt(p1, p1.length);
        byte[] e2 = sender.encrypt(p2, p2.length);
        byte[] e3 = sender.encrypt(p3, p3.length);

        // Deliver packet 1 in order
        assertTrue(Arrays.equals(p1, receiver.decrypt(e1, e1.length)));
        // Skip packet 2 and deliver packet 3 (triggers else branch + history check)
        byte[] d3 = receiver.decrypt(e3, e3.length);
        assertNotNull("Skipped-ahead packet must not be falsely rejected by mEncryptIV[0] collision", d3);
        assertTrue(Arrays.equals(p3, d3));
        assertEquals(1, receiver.getLost());

        // Now deliver late packet 2 (out of order)
        byte[] d2 = receiver.decrypt(e2, e2.length);
        assertNotNull("Late out-of-order packet must decrypt cleanly", d2);
        assertTrue(Arrays.equals(p2, d2));
        assertEquals(3, receiver.getGood());
        assertEquals(1, receiver.getLate());
        assertEquals(0, receiver.getLost());

        // Replaying packet 2 MUST be rejected (mDecryptHistory[iv0] == mDecryptIV[1])
        long errorsBefore = receiver.getRxDecryptErrors();
        assertNull("Replayed packet must be rejected", receiver.decrypt(e2, e2.length));
        assertEquals(errorsBefore + 1, receiver.getRxDecryptErrors());
    }

    /**
     * Regression test for L186 bug: when mDecryptIV[0] >= 0x80 (negative as signed byte),
     * lost packet calculation must mask (mDecryptIV[0] & 0xFF) instead of sign-extending and adding +256.
     */
    public void testPacketLossHighByteUnsignedAccounting() throws Exception {
        LegacyCryptState sender = new LegacyCryptState();
        LegacyCryptState receiver = new LegacyCryptState();

        byte[] key = makeBytes(16, 77);
        byte[] iv = new byte[16];
        iv[0] = (byte) 0x90; // Signed byte is -112; unsigned is 144
        iv[1] = 0x02;

        initPair(sender, receiver, key, iv, makeBytes(16, 78));

        // Encrypt 5 packets (iv[0] = 0x91, 0x92, 0x93, 0x94, 0x95)
        byte[] e1 = sender.encrypt("p1".getBytes(), 2);
        sender.encrypt("p2".getBytes(), 2); // dropped
        sender.encrypt("p3".getBytes(), 2); // dropped
        sender.encrypt("p4".getBytes(), 2); // dropped
        byte[] e5 = sender.encrypt("p5".getBytes(), 2);

        assertNotNull(receiver.decrypt(e1, e1.length));
        assertEquals(0, receiver.getLost());

        assertNotNull(receiver.decrypt(e5, e5.length));
        assertEquals("Lost count across 0x91->0x95 must be 3, not 3+256", 3, receiver.getLost());
        assertEquals(2, receiver.getGood());
    }

    /**
     * Verifies lost-packet accounting across 0xFF -> 0x00 IV wraparound.
     */
    public void testPacketLossWraparoundAccounting() throws Exception {
        LegacyCryptState sender = new LegacyCryptState();
        LegacyCryptState receiver = new LegacyCryptState();

        byte[] key = makeBytes(16, 88);
        byte[] iv = new byte[16];
        iv[0] = (byte) 0xFD;
        iv[1] = 0x01;

        initPair(sender, receiver, key, iv, makeBytes(16, 89));

        byte[] eFE = sender.encrypt("fe".getBytes(), 2);
        sender.encrypt("ff".getBytes(), 2); // dropped
        sender.encrypt("00".getBytes(), 2); // dropped
        sender.encrypt("01".getBytes(), 2); // dropped
        byte[] e02 = sender.encrypt("02".getBytes(), 2);

        assertNotNull(receiver.decrypt(eFE, eFE.length));
        byte[] d02 = receiver.decrypt(e02, e02.length);
        assertNotNull(d02);
        assertTrue(Arrays.equals("02".getBytes(), d02));
        assertEquals(3, receiver.getLost());
        assertEquals((byte) 0x02, receiver.getDecryptIV()[0]);
        assertEquals((byte) 0x02, receiver.getDecryptIV()[1]);
    }

    /**
     * Verifies setDecryptIV() thread-safely resynchronizes IV and increments resync counter.
     */
    public void testSetDecryptIVResync() throws Exception {
        LegacyCryptState sender = new LegacyCryptState();
        LegacyCryptState receiver = new LegacyCryptState();

        byte[] key = makeBytes(16, 99);
        byte[] initialIv = makeBytes(16, 100);
        initPair(sender, receiver, key, initialIv, makeBytes(16, 101));

        // Sender advances far ahead (out of sync)
        for (int i = 0; i < 400; i++) {
            sender.encrypt("lost".getBytes(), 4);
        }

        // Server sends resync nonce to receiver
        byte[] syncedNonce = sender.getEncryptIV();
        receiver.setDecryptIV(syncedNonce);
        assertEquals(1, receiver.getResync());
        assertTrue(Arrays.equals(syncedNonce, receiver.getDecryptIV()));

        // Next packet from sender must decrypt cleanly
        byte[] msg = "after-resync".getBytes();
        byte[] enc = sender.encrypt(msg, msg.length);
        byte[] dec = receiver.decrypt(enc, enc.length);
        assertNotNull("Packet after setDecryptIV resync must decrypt", dec);
        assertTrue(Arrays.equals(msg, dec));
    }

    public void testTamperedPacketIncrementsDecryptErrorsAndRestoresIV() throws Exception {
        LegacyCryptState sender = new LegacyCryptState();
        LegacyCryptState receiver = new LegacyCryptState();
        initPair(sender, receiver, makeBytes(16, 11), makeBytes(16, 12), makeBytes(16, 13));

        byte[] origIv = receiver.getDecryptIV();
        byte[] enc = sender.encrypt("secret-audio-frame".getBytes(), 18);
        enc[enc.length - 1] ^= 0x01; // Corrupt ciphertext

        assertNull("Tampered packet must fail tag verification", receiver.decrypt(enc, enc.length));
        assertEquals(1, receiver.getRxDecryptErrors());
        assertTrue("Decrypt IV must be restored on tag mismatch", Arrays.equals(origIv, receiver.getDecryptIV()));
    }

    /**
     * Verifies TX encrypt and RX decrypt run concurrently on separate locks/ciphers without errors.
     */
    public void testConcurrentEncryptDecrypt() throws Exception {
        final LegacyCryptState nodeA = new LegacyCryptState();
        final LegacyCryptState nodeB = new LegacyCryptState();
        initPair(nodeA, nodeB, makeBytes(16, 55), makeBytes(16, 56), makeBytes(16, 57));

        final int iterations = 300;
        // Pre-generate B->A packets so thread 2 can decrypt on nodeA while thread 1 encrypts on nodeA
        final byte[][] incomingPlain = new byte[iterations][];
        final byte[][] incomingEnc = new byte[iterations][];
        for (int i = 0; i < iterations; i++) {
            incomingPlain[i] = makeBytes(40 + (i % 32), 1000 + i);
            incomingEnc[i] = nodeB.encrypt(incomingPlain[i], incomingPlain[i].length);
        }

        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);

        Thread txThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        byte[] plain = makeBytes(48, 2000 + i);
                        byte[] enc = nodeA.encrypt(plain, plain.length);
                        byte[] dec = nodeB.decrypt(enc, enc.length);
                        if (dec == null || !Arrays.equals(plain, dec)) {
                            throw new AssertionError("TX->RX mismatch at " + i);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });

        Thread rxThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        byte[] dec = nodeA.decrypt(incomingEnc[i], incomingEnc[i].length);
                        if (dec == null || !Arrays.equals(incomingPlain[i], dec)) {
                            throw new AssertionError("RX mismatch at " + i);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });

        txThread.start();
        rxThread.start();
        start.countDown();
        done.await();

        if (failure.get() != null) {
            fail("Concurrent TX/RX failed: " + failure.get());
        }
        assertEquals(iterations, nodeA.getGood());
        assertEquals(iterations, nodeB.getGood());
    }
}
