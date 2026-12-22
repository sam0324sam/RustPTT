package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class VoiceSendQueueTest {
    private static final class FakeTransport implements VoiceSendQueue.Transport {
        boolean ready = true;
        final List<Integer> sent = new ArrayList<>();

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public void send(byte[] data, int length) {
            sent.add((int) data[0]);
        }
    }

    private static final class FakeScheduler implements VoiceSendQueue.RetryScheduler {
        final List<Runnable> pending = new ArrayList<>();

        @Override
        public void scheduleRetry(Runnable flush, long delayMs) {
            pending.add(flush);
        }

        void runAll() {
            List<Runnable> now = new ArrayList<>(pending);
            pending.clear();
            for (Runnable r : now) {
                r.run();
            }
        }
    }

    private static byte[] packet(int seq) {
        return new byte[]{(byte) seq, 0, 0};
    }

    @Test
    public void healthyTransportSendsAtOnceWithoutRetries() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        for (int i = 1; i <= 5; i++) {
            q.offer(packet(i), 3);
        }
        assertEquals(List.of(1, 2, 3, 4, 5), t.sent);
        assertEquals(0, q.size());
        assertTrue(s.pending.isEmpty());
        assertEquals(0, q.takeHighWater());
    }

    @Test
    public void holdsWhileTheTransportIsDownAndFlushesInOrder() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        t.ready = false;
        for (int i = 1; i <= 4; i++) {
            q.offer(packet(i), 3);
        }
        assertTrue(t.sent.isEmpty());
        assertEquals(4, q.size());
        assertEquals(1, s.pending.size()); // one retry, not one per packet
        s.runAll(); // still down: retries again
        assertEquals(1, s.pending.size());
        t.ready = true;
        q.offer(packet(5), 3); // a new packet must not overtake the waiting ones
        assertEquals(List.of(1, 2, 3, 4, 5), t.sent);
        assertEquals(4, q.takeHighWater());
    }

    @Test
    public void retryFlushesOnceTheTransportIsBack() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        t.ready = false;
        q.offer(packet(1), 3);
        q.offer(packet(2), 3);
        t.ready = true;
        s.runAll();
        assertEquals(List.of(1, 2), t.sent);
        assertTrue(s.pending.isEmpty());
    }

    @Test
    public void capDropsTheOldest() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 3);
        t.ready = false;
        for (int i = 1; i <= 5; i++) {
            q.offer(packet(i), 3);
        }
        assertEquals(3, q.size());
        assertEquals(2, q.droppedPackets());
        t.ready = true;
        q.flush();
        assertEquals(List.of(3, 4, 5), t.sent);
    }

    @Test
    public void deadServerDropsEverything() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        t.ready = false;
        q.offer(packet(1), 3);
        q.offer(packet(2), 3);
        assertEquals(2, q.dropAll());
        t.ready = true;
        s.runAll();
        assertTrue(t.sent.isEmpty());
        assertTrue(s.pending.isEmpty()); // retries end with the queue
    }

    @Test
    public void terminatorLeavesAfterTheVoiceItEnds() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        t.ready = false;
        q.offer(packet(1), 3);
        q.offer(packet(2), 3);
        q.offer(packet(99), 3); // the encoder's terminator after release
        t.ready = true;
        s.runAll();
        assertEquals(List.of(1, 2, 99), t.sent);
    }

    @Test
    public void queuedPacketsAreCopies() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        t.ready = false;
        byte[] reused = packet(7);
        q.offer(reused, 3);
        reused[0] = 8; // the caller reuses its buffer for the next packet
        t.ready = true;
        q.flush();
        assertEquals(List.of(7), t.sent);
    }

    @Test
    public void listenerSeesEverySend() {
        FakeTransport t = new FakeTransport();
        FakeScheduler s = new FakeScheduler();
        VoiceSendQueue q = new VoiceSendQueue(t, s, 10);
        List<Integer> behind = new ArrayList<>();
        q.setListener((nanos, queuedBehind) -> behind.add(queuedBehind));
        t.ready = false;
        q.offer(packet(1), 3);
        q.offer(packet(2), 3);
        t.ready = true;
        q.flush();
        assertEquals(List.of(1, 0), behind);
    }

    @Test
    public void capacityCoversThreeSecondsAtTheSmallestPacket() {
        assertEquals(300, VoiceSendQueue.packetsFor(3000, 10));
        assertEquals(1, VoiceSendQueue.packetsFor(0, 10));
    }
}
