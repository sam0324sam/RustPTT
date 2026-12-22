package se.lublin.humla.net;

import org.junit.Assume;
import org.junit.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.UdpEngineNative;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * The old and new crypt paths on the same packets: the Java OCB of the removed Java UDP path
 * ({@link LegacyCryptState}, javax AES) against the Rust UDP engine that {@link CryptSession} drives.
 *
 * <ul>
 *     <li>TX: the same plaintexts must produce byte-identical datagrams, with the same nonce
 *     sequence.</li>
 *     <li>RX: one server-side sender, and one sequence with lost, late and replayed packets and a
 *     server-nonce resync. Rust and the Java receiver must accept the same packets, deliver the
 *     same bytes, and count the same good, late, lost and failures.</li>
 * </ul>
 * Needs the host build of libmumla_native (skipped without it, like NativeAudioTest).
 */
public class CryptParityTest {
    private static final byte[] KEY = filled(0x11);
    private static final byte[] CLIENT_NONCE = filled(0x40);
    private static final byte[] SERVER_NONCE = filled(0x70);
    private static final byte[] SERVER_NONCE_2 = filled(0x90);

    private static byte[] filled(int seed) {
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (byte) (seed + i * 3);
        }
        return out;
    }

    /** A UDP ping (type 1): the engine hands its plaintext back through poll events. */
    private static byte[] ping(int n) {
        byte[] p = new byte[12];
        p[0] = 0x20;
        for (int i = 1; i < p.length; i++) {
            p[i] = (byte) (n * 7 + i);
        }
        p[1] = (byte) (n & 0x7F); // 1-byte varint first, so every packet differs
        return p;
    }

    private static LegacyCryptState javaCrypt(byte[] eiv, byte[] div) throws Exception {
        LegacyCryptState c = new LegacyCryptState(false); // javax AES/ECB OCB, the Java UDP path
        c.setKeys(KEY, eiv, div);
        return c;
    }

    @Test
    public void rustEngineMatchesJavaOcbOnTheSamePackets() throws Exception {
        Assume.assumeTrue("Native library mumla_native must be loaded", NativeAudio.isAvailable());

        DatagramSocket server = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(2000);
        long engine = UdpEngineNative.udpEngineConnect("127.0.0.1", server.getLocalPort(), 0L);
        assertNotEquals(0L, engine);
        CryptSession session = new CryptSession();
        try {
            session.applyCryptSetup(false, KEY, CLIENT_NONCE, SERVER_NONCE);
            session.attachEngine(engine);
            session.syncKeysToEngine();

            // --- TX: Rust engine vs Java client, same plaintexts ---
            LegacyCryptState javaClient = javaCrypt(CLIENT_NONCE, SERVER_NONCE);
            LegacyCryptState javaServerRx = javaCrypt(SERVER_NONCE, CLIENT_NONCE);
            SocketAddress engineAddr = null;
            byte[] buf = new byte[2048];
            for (int n = 0; n < 300; n++) { // past one IV byte wrap
                byte[] plain = ping(n);
                assertTrue(UdpEngineNative.udpEngineSend(engine, plain, plain.length));
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                server.receive(dp);
                engineAddr = dp.getSocketAddress();
                byte[] fromRust = Arrays.copyOf(dp.getData(), dp.getLength());
                byte[] fromJava = javaClient.encrypt(plain, plain.length);
                assertArrayEquals("TX datagram " + n, fromJava, fromRust);
                assertArrayEquals("server decrypt " + n, plain,
                        javaServerRx.decrypt(fromRust, fromRust.length));
            }
            assertArrayEquals("client nonce reply = Rust TX IV = Java TX IV",
                    javaClient.getEncryptIV(), session.applyCryptSetup(true, null, null, null));

            // --- RX: one server sender, lost / late / replay / resync ---
            LegacyCryptState serverTx = javaCrypt(SERVER_NONCE, CLIENT_NONCE);
            List<byte[]> sealed = new ArrayList<>();
            for (int n = 0; n < 12; n++) {
                byte[] plain = ping(100 + n);
                sealed.add(serverTx.encrypt(plain, plain.length));
            }
            LegacyCryptState javaRx = javaCrypt(CLIENT_NONCE, SERVER_NONCE);
            int[] order = {0, 1, 3, 2, 2, 4, 7, 5, 5, 8, 6, 9, 11}; // 10 never arrives (lost)
            for (int idx : order) {
                deliver(server, engineAddr, engine, javaRx, sealed.get(idx), "packet " + idx);
            }

            // Server-nonce resync: the server restarts its TX IV, the client takes it as decrypt IV.
            LegacyCryptState serverTx2 = javaCrypt(SERVER_NONCE_2, CLIENT_NONCE);
            session.applyCryptSetup(true, null, null, SERVER_NONCE_2);
            javaRx.setDecryptIV(SERVER_NONCE_2);
            deliver(server, engineAddr, engine, javaRx, sealed.get(10), "old-IV packet after resync");
            for (int n = 0; n < 4; n++) {
                byte[] plain = ping(200 + n);
                byte[] packet = serverTx2.encrypt(plain, plain.length);
                deliver(server, engineAddr, engine, javaRx, packet, "post-resync " + n);
                if (n == 1) {
                    deliver(server, engineAddr, engine, javaRx, packet, "post-resync replay");
                }
            }

            session.syncEngineStats();
            assertEquals("good", javaRx.getGood(), session.getGood());
            assertEquals("late", javaRx.getLate(), session.getLate());
            assertEquals("lost", javaRx.getLost(), session.getLost());
            assertEquals("failed decrypts", javaRx.getRxDecryptErrors(), session.getRxDecryptErrors());
            assertEquals(1, session.getResync());
            assertTrue(javaRx.getGood() > 0 && javaRx.getLate() > 0 && javaRx.getLost() > 0
                    && javaRx.getRxDecryptErrors() > 0);
        } finally {
            session.detachEngine();
            UdpEngineNative.udpEngineDisconnect(engine);
            server.close();
        }
    }

    /** Sends one datagram to the engine and checks it does what the Java receiver does with it. */
    private static void deliver(DatagramSocket server, SocketAddress engineAddr, long engine,
                                LegacyCryptState javaRx, byte[] packet, String what) throws Exception {
        byte[] javaPlain = new byte[packet.length];
        int javaLen = javaRx.decryptInto(packet, packet.length, javaPlain);
        server.send(new DatagramPacket(packet, packet.length, engineAddr));
        byte[] event = new byte[64];
        int got = UdpEngineNative.udpEnginePollEvent(engine, event, javaLen >= 0 ? 2000 : 300);
        if (javaLen >= 0) {
            assertEquals(what + ": Rust must accept it like Java", javaLen, got);
            assertArrayEquals(what, Arrays.copyOf(javaPlain, javaLen), Arrays.copyOf(event, got));
        } else {
            assertTrue(what + ": Rust must reject it like Java (event " + got + ")", got <= 0);
        }
    }
}
