package se.lublin.humla.net;

import org.jetbrains.annotations.Nullable;
import org.junit.Test;

import java.security.InvalidKeyException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

/**
 * CryptSession replaces CryptSetupHandler.apply plus HumlaUDP's key, IV and stats syncs. The
 * scenario test runs the old code (a verbatim copy, {@link Legacy}) and CryptSession through the
 * same CryptSetup and engine sequence. Both must make the same engine calls with the same
 * bytes, return the same replies, and leave the same Java IVs and counters. The remaining tests
 * are the old CryptSetupHandler tests, ported.
 */
public class CryptSessionTest {

    /** Records every engine call; answers like the native engine, or as scripted. */
    private static final class FakeEngine implements CryptSession.Engine {
        final List<String> calls = new ArrayList<>();
        boolean setDecryptResult = true;
        byte[] encryptIv;
        long[] stats = {0, 0, 0, 0, 0};

        @Override
        public boolean setCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv) {
            calls.add("keys h=" + handle + " " + Arrays.toString(key) + Arrays.toString(encIv)
                    + Arrays.toString(decIv));
            return true;
        }

        @Override
        public boolean setDecryptIv(long handle, byte[] decIv) {
            calls.add("div h=" + handle + " " + Arrays.toString(decIv));
            return setDecryptResult;
        }

        @Override
        public boolean getEncryptIv(long handle, byte[] outEncIv) {
            calls.add("getEiv h=" + handle);
            if (encryptIv == null) {
                return false;
            }
            System.arraycopy(encryptIv, 0, outEncIv, 0, encryptIv.length);
            return true;
        }

        @Override
        public void getStats(long handle, long[] outStats) {
            calls.add("stats h=" + handle);
            System.arraycopy(stats, 0, outStats, 0, stats.length);
        }
    }

    /** Verbatim copy of CryptSetupHandler.apply and HumlaUDP's sync methods before the move. */
    private static final class Legacy {
        final LegacyCryptState crypt;
        final FakeEngine engine;
        volatile long mNativeUdpHandle;
        private final long[] mNativeStatsScratch = new long[5];

        Legacy(LegacyCryptState crypt, FakeEngine engine) {
            this.crypt = crypt;
            this.engine = engine;
        }

        // --- HumlaUDP (NativeCrypt) ---
        boolean hasNativeEngine() {
            return mNativeUdpHandle != 0L;
        }

        void syncCryptStateKeys() {
            long udpHandle = mNativeUdpHandle;
            if (udpHandle != 0L && crypt.isValid()) {
                engine.setCryptKeys(udpHandle, crypt.getRawKeyCopy(), crypt.getEncryptIV(),
                        crypt.getDecryptIV());
            }
        }

        boolean setNativeDecryptIv(byte[] div) {
            long udpHandle = mNativeUdpHandle;
            return udpHandle != 0L && engine.setDecryptIv(udpHandle, div);
        }

        @Nullable
        byte[] getNativeEncryptIv() {
            long udpHandle = mNativeUdpHandle;
            if (udpHandle == 0L) {
                return null;
            }
            byte[] encIv = new byte[CryptState.AES_BLOCK_SIZE];
            return engine.getEncryptIv(udpHandle, encIv) ? encIv : null;
        }

        void syncNativeCryptStats() {
            long udpHandle = mNativeUdpHandle;
            if (udpHandle == 0L) {
                return;
            }
            synchronized (mNativeStatsScratch) {
                engine.getStats(udpHandle, mNativeStatsScratch);
                crypt.setNativeRxStats(mNativeStatsScratch[0], mNativeStatsScratch[1],
                        mNativeStatsScratch[2], mNativeStatsScratch[3]);
            }
        }

        // --- CryptSetupHandler.apply (udp == null when !udpStarted) ---
        @Nullable
        byte[] apply(boolean udpStarted, @Nullable byte[] key, @Nullable byte[] clientNonce,
                     @Nullable byte[] serverNonce) throws InvalidKeyException {
            Legacy udp = udpStarted ? this : null;
            if (key != null && clientNonce != null && serverNonce != null) {
                if (key.length == CryptState.AES_BLOCK_SIZE
                        && clientNonce.length == CryptState.AES_BLOCK_SIZE
                        && serverNonce.length == CryptState.AES_BLOCK_SIZE) {
                    crypt.setKeys(key, clientNonce, serverNonce);
                    if (udp != null) {
                        udp.syncCryptStateKeys();
                    }
                }
                return null;
            } else if (serverNonce != null) {
                if (serverNonce.length == CryptState.AES_BLOCK_SIZE) {
                    crypt.setDecryptIV(serverNonce);
                    if (udp == null) {
                        engine.calls.add("log java");
                    } else if (udp.setNativeDecryptIv(serverNonce)) {
                        engine.calls.add("log native");
                    } else {
                        udp.syncCryptStateKeys();
                        engine.calls.add(udp.hasNativeEngine() ? "log full-sync" : "log java");
                    }
                }
                return null;
            } else {
                byte[] encryptIv = udp != null ? udp.getNativeEncryptIv() : null;
                if (encryptIv != null) {
                    return encryptIv;
                }
                return crypt.getEncryptIV();
            }
        }
    }

    private static byte[] filled(int len, int seed) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) (seed + i);
        }
        return out;
    }

    private final byte[] key = filled(16, 0x10);
    private final byte[] cn = filled(16, 0x40);
    private final byte[] sn = filled(16, 0x70);

    /** One step of the scenario, applied to both implementations. */
    private interface Step {
        @Nullable byte[] old(Legacy legacy) throws Exception;

        @Nullable byte[] now(CryptSession session) throws Exception;
    }

    private static Step setup(boolean udp, byte[] k, byte[] c, byte[] s) {
        return new Step() {
            public byte[] old(Legacy l) throws Exception {
                return l.apply(udp, k, c, s);
            }

            public byte[] now(CryptSession n) throws Exception {
                return n.applyCryptSetup(udp, k, c, s);
            }
        };
    }

    private static Step attach(long handle) {
        return new Step() {
            public byte[] old(Legacy l) {
                l.mNativeUdpHandle = handle;
                l.syncCryptStateKeys();
                return null;
            }

            public byte[] now(CryptSession n) {
                n.attachEngine(handle);
                n.syncKeysToEngine();
                return null;
            }
        };
    }

    private static Step detach() {
        return new Step() {
            public byte[] old(Legacy l) {
                l.mNativeUdpHandle = 0L;
                return null;
            }

            public byte[] now(CryptSession n) {
                n.detachEngine();
                return null;
            }
        };
    }

    private static Step stats() {
        return new Step() {
            public byte[] old(Legacy l) {
                l.syncNativeCryptStats();
                return null;
            }

            public byte[] now(CryptSession n) {
                n.syncEngineStats();
                return null;
            }
        };
    }

    @Test
    public void sameEngineCallsRepliesAndStateAsTheOldPathThroughAFullConnection() throws Exception {
        byte[] sn2 = filled(16, 0xA0);
        byte[] sn3 = filled(16, 0xB0);
        byte[] engineIv = filled(16, 0xC0);
        Step[] scenario = {
                setup(false, null, null, null),            // client nonce request before keys
                setup(false, null, null, sn2),             // resync before keys and before UDP
                setup(false, key, cn, sn),                 // keys before UDP starts
                setup(false, null, null, null),            // reply without UDP: Java IV
                attach(7L),                                // engine starts: full sync
                setup(true, null, null, sn2),              // resync: engine decrypt IV only
                setup(true, null, null, null),             // reply: engine's TX IV
                stats(),
                setup(true, null, null, filled(15, 1)),    // wrong size: ignored
                setup(true, key, cn, filled(15, 1)),       // wrong size: ignored
                setup(true, key, cn, sn3),                 // rekey with the engine running
                stats(),
                detach(),                                  // UDP failed
                setup(true, null, null, sn3),              // HumlaUDP gone from the engine
                setup(false, null, null, sn2),             // and from the connection
                setup(false, null, null, null),
                stats(),
        };

        FakeEngine oldEngine = new FakeEngine();
        FakeEngine newEngine = new FakeEngine();
        for (FakeEngine e : new FakeEngine[]{oldEngine, newEngine}) {
            e.encryptIv = engineIv;
            e.stats = new long[]{11, 2, 3, 4, 5};
        }
        LegacyCryptState oldState = new LegacyCryptState(false);
        CryptState newState = new CryptState();
        Legacy legacy = new Legacy(oldState, oldEngine);
        CryptSession session = new CryptSession(newState, newEngine);

        for (int i = 0; i < scenario.length; i++) {
            byte[] oldReply = scenario[i].old(legacy);
            byte[] newReply = scenario[i].now(session);
            assertArrayEquals("reply of step " + i, oldReply, newReply);
            assertArrayEquals("encrypt IV after step " + i, oldState.getEncryptIV(), newState.getEncryptIV());
            assertArrayEquals("decrypt IV after step " + i, oldState.getDecryptIV(), newState.getDecryptIV());
            assertEquals("resync count after step " + i, oldState.getResync(), newState.getResync());
            assertEquals("good after step " + i, oldState.getGood(), newState.getGood());
            assertEquals("valid after step " + i, oldState.isValid(), newState.isValid());
        }
        // The new path logs through android.util.Log (stubbed); compare the engine calls only.
        List<String> oldCalls = new ArrayList<>(oldEngine.calls);
        oldCalls.removeIf(c -> c.startsWith("log "));
        assertEquals(oldCalls, newEngine.calls);
        assertEquals(11, newState.getGood());
    }

    private CryptSession keyedSession(FakeEngine engine) throws Exception {
        CryptSession session = new CryptSession(new CryptState(), engine);
        assertNull(session.applyCryptSetup(true, key, cn, sn));
        session.attachEngine(1L);
        session.syncKeysToEngine();
        engine.calls.clear();
        return session;
    }

    @Test
    public void fullSetupSyncsTheRunningEngine() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = new CryptSession(new CryptState(), engine);
        session.attachEngine(3L);

        assertNull(session.applyCryptSetup(true, key, cn, sn));

        assertEquals(1, engine.calls.size());
        assertEquals("keys h=3 " + Arrays.toString(key) + Arrays.toString(cn) + Arrays.toString(sn),
                engine.calls.get(0));
    }

    @Test
    public void serverNonceOnlyUpdatesOnlyTheEngineDecryptIv() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = keyedSession(engine);
        byte[] sn2 = filled(16, 0xA0);

        assertNull(session.applyCryptSetup(true, null, null, sn2));

        assertEquals(List.of("div h=1 " + Arrays.toString(sn2)), engine.calls);
        assertEquals(1, session.getResync());
    }

    @Test
    public void serverNonceOnlyFallsBackToFullSyncWhenTheEngineRejects() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = keyedSession(engine);
        engine.setDecryptResult = false;
        byte[] sn2 = filled(16, 0xA0);

        assertNull(session.applyCryptSetup(true, null, null, sn2));

        assertEquals(2, engine.calls.size());
        assertEquals("keys h=1 " + Arrays.toString(key) + Arrays.toString(cn) + Arrays.toString(sn2),
                engine.calls.get(1));
    }

    @Test
    public void emptyRequestRepliesWithTheEngineTxIvElseTheJavaIv() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = keyedSession(engine);
        byte[] engineIv = filled(16, 0xC0);
        assertFalse(Arrays.equals(engineIv, cn));

        assertArrayEquals(cn, session.applyCryptSetup(true, null, null, null));
        engine.encryptIv = engineIv;
        assertArrayEquals(engineIv, session.applyCryptSetup(true, null, null, null));
        assertArrayEquals(cn, session.applyCryptSetup(false, null, null, null));
        session.detachEngine();
        assertArrayEquals(cn, session.applyCryptSetup(true, null, null, null));
    }

    @Test
    public void wrongSizeNoncesAreIgnored() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = keyedSession(engine);
        byte[] shortSn = filled(15, 0xA0);

        assertNull(session.applyCryptSetup(true, null, null, shortSn));
        assertNull(session.applyCryptSetup(true, key, cn, shortSn));

        assertEquals(List.of(), engine.calls);
        assertEquals(0, session.getResync());
    }

    @Test
    public void engineStatsAreReportedOnlyWhileAttached() throws Exception {
        FakeEngine engine = new FakeEngine();
        CryptSession session = keyedSession(engine);
        engine.stats = new long[]{9, 1, 2, 3, 4};

        session.syncEngineStats();
        assertEquals(9, session.getGood());
        assertEquals(1, session.getLate());
        assertEquals(2, session.getLost());
        assertEquals(3, session.getRxDecryptErrors());

        session.detachEngine();
        engine.stats = new long[]{99, 99, 99, 99, 99};
        session.syncEngineStats();
        assertEquals(9, session.getGood());
    }
}
