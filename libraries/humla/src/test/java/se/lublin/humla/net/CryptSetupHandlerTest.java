package se.lublin.humla.net;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public class CryptSetupHandlerTest {

    private static final class FakeNative implements CryptSetupHandler.NativeCrypt {
        int syncCount;
        int getEncryptIvCount;
        final List<byte[]> decryptIvs = new ArrayList<>();
        boolean setResult = true;
        byte[] encryptIv;

        @Override
        public void syncCryptStateKeys() {
            syncCount++;
        }

        @Override
        public boolean setNativeDecryptIv(byte[] div) {
            decryptIvs.add(Arrays.copyOf(div, div.length));
            return setResult;
        }

        @Override
        public byte[] getNativeEncryptIv() {
            getEncryptIvCount++;
            return encryptIv == null ? null : Arrays.copyOf(encryptIv, encryptIv.length);
        }

        int totalCalls() {
            return syncCount + getEncryptIvCount + decryptIvs.size();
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

    private CryptState setUpCrypt(FakeNative fake) throws Exception {
        CryptState crypt = new CryptState(false);
        assertNull(CryptSetupHandler.apply(crypt, fake, key, cn, sn));
        return crypt;
    }

    @Test
    public void fullSetupSetsJavaKeysAndSyncsNative() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = new CryptState(false);

        assertNull(CryptSetupHandler.apply(crypt, fake, key, cn, sn));

        assertEquals(1, fake.syncCount);
        assertEquals(0, fake.decryptIvs.size());
        assertArrayEquals(cn, crypt.getEncryptIV());
        assertArrayEquals(sn, crypt.getDecryptIV());
    }

    @Test
    public void serverNonceOnlyUpdatesOnlyNativeDecryptIv() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = setUpCrypt(fake);
        byte[] sn2 = filled(16, 0xA0);

        assertNull(CryptSetupHandler.apply(crypt, fake, null, null, sn2));

        assertEquals(1, fake.decryptIvs.size());
        assertArrayEquals(sn2, fake.decryptIvs.get(0));
        assertEquals(1, fake.syncCount);
        assertArrayEquals(sn2, crypt.getDecryptIV());
        assertArrayEquals(cn, crypt.getEncryptIV());
    }

    @Test
    public void serverNonceOnlyFallsBackToFullSyncWhenNativeRejects() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = setUpCrypt(fake);
        fake.setResult = false;
        byte[] sn2 = filled(16, 0xA0);

        assertNull(CryptSetupHandler.apply(crypt, fake, null, null, sn2));

        assertEquals(1, fake.decryptIvs.size());
        assertEquals(2, fake.syncCount);
        assertArrayEquals(sn2, crypt.getDecryptIV());
    }

    @Test
    public void serverNonceOnlyWithoutNativeUpdatesJava() throws Exception {
        CryptState crypt = setUpCrypt(new FakeNative());
        byte[] sn2 = filled(16, 0xA0);

        assertNull(CryptSetupHandler.apply(crypt, null, null, null, sn2));

        assertArrayEquals(sn2, crypt.getDecryptIV());
    }

    @Test
    public void emptyRequestRepliesWithNativeEncryptIv() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = setUpCrypt(fake);
        byte[] nativeIv = filled(16, 0xC0);
        assertFalse(Arrays.equals(nativeIv, cn));
        fake.encryptIv = nativeIv;

        assertArrayEquals(nativeIv, CryptSetupHandler.apply(crypt, fake, null, null, null));
        assertEquals(1, fake.syncCount);
    }

    @Test
    public void emptyRequestFallsBackToJavaIv() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = setUpCrypt(fake);

        assertArrayEquals(cn, CryptSetupHandler.apply(crypt, null, null, null, null));

        fake.encryptIv = null;
        assertArrayEquals(cn, CryptSetupHandler.apply(crypt, fake, null, null, null));
        assertEquals(1, fake.getEncryptIvCount);
    }

    @Test
    public void wrongSizeNoncesAreIgnored() throws Exception {
        FakeNative fake = new FakeNative();
        CryptState crypt = setUpCrypt(fake);
        int callsBefore = fake.totalCalls();
        long resyncBefore = crypt.getResync();
        byte[] shortSn = filled(15, 0xA0);

        assertNull(CryptSetupHandler.apply(crypt, fake, null, null, shortSn));
        assertNull(CryptSetupHandler.apply(crypt, fake, key, cn, shortSn));

        assertEquals(callsBefore, fake.totalCalls());
        assertEquals(resyncBefore, crypt.getResync());
        assertArrayEquals(cn, crypt.getEncryptIV());
        assertArrayEquals(sn, crypt.getDecryptIV());
    }
}
