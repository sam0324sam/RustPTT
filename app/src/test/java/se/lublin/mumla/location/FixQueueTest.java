package se.lublin.mumla.location;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

import se.lublin.humla.protobuf.Mumble;

public class FixQueueTest {
    private static final class MemStore implements FixQueue.Store {
        String json;
        long seq;

        @Override
        public String load() {
            return json;
        }

        @Override
        public void save(String j) {
            json = j;
        }

        @Override
        public long loadSeq() {
            return seq;
        }

        @Override
        public void saveSeq(long s) {
            seq = s;
        }
    }

    private static FixQueue newQueue(MemStore s) {
        return new FixQueue(s, Runnable::run);
    }

    private static boolean addAt(FixQueue q, long t) {
        return q.add(t, 25.0, 121.0, 5f, 10.0, 0);
    }

    @Test
    public void seqIsMonotonic() {
        FixQueue q = newQueue(new MemStore());
        addAt(q, 1000);
        addAt(q, 2000);
        addAt(q, 3000);
        List<Mumble.RustpttFix> p = q.pendingFixes(10);
        assertEquals(3, p.size());
        assertTrue(p.get(0).getSeq() < p.get(1).getSeq());
        assertTrue(p.get(1).getSeq() < p.get(2).getSeq());
    }

    @Test
    public void seqAndQueueSurviveReload() {
        MemStore s = new MemStore();
        FixQueue q = newQueue(s);
        addAt(q, 1000);
        addAt(q, 2000);
        long lastSeq = q.pendingFixes(10).get(1).getSeq();

        FixQueue q2 = newQueue(s);
        assertEquals(2, q2.size());
        assertEquals(2000L, q2.pendingFixes(10).get(1).getTimeMs());
        addAt(q2, 3000);
        List<Mumble.RustpttFix> p = q2.pendingFixes(10);
        assertEquals(3, p.size());
        assertEquals(lastSeq + 1, p.get(2).getSeq());
    }

    @Test
    public void seqSurvivesReloadEvenWhenQueueWasAcked() {
        MemStore s = new MemStore();
        FixQueue q = newQueue(s);
        addAt(q, 1000);
        long seq = q.pendingFixes(1).get(0).getSeq();
        q.onFixAck(seq);
        FixQueue q2 = newQueue(s);
        assertEquals(0, q2.size());
        addAt(q2, 2000);
        assertEquals(seq + 1, q2.pendingFixes(1).get(0).getSeq());
    }

    @Test
    public void capDropsOldestAt200() {
        FixQueue q = newQueue(new MemStore());
        for (int i = 0; i < 205; i++) {
            addAt(q, 1000L + i);
        }
        assertEquals(200, q.size());
        assertEquals(1005L, q.pendingFixes(1).get(0).getTimeMs());
    }

    @Test
    public void ackRemovesUpToSeq() {
        FixQueue q = newQueue(new MemStore());
        for (int i = 0; i < 5; i++) {
            addAt(q, 1000L + i);
        }
        long third = q.pendingFixes(5).get(2).getSeq();
        q.onFixAck(third);
        assertEquals(2, q.size());
        assertEquals(third + 1, q.pendingFixes(5).get(0).getSeq());
    }

    @Test
    public void pendingFixesReturnsCapped() {
        FixQueue q = newQueue(new MemStore());
        for (int i = 0; i < 10; i++) {
            addAt(q, 1000L + i);
        }
        assertEquals(4, q.pendingFixes(4).size());
        assertEquals(10, q.size());
    }

    @Test
    public void identicalLastKnownIsNotEnqueued() {
        FixQueue q = newQueue(new MemStore());
        assertTrue(q.add(5000, 25.0, 121.0, 8f, null, 2));
        assertFalse(q.add(5000, 25.0, 121.0, 8f, null, 2));
        assertEquals(1, q.size());
        assertTrue(q.add(6000, 25.0, 121.0, 8f, null, 2));
        // A GPS fix with the same time and place is still kept.
        assertTrue(q.add(6000, 25.0, 121.0, 8f, null, 0));
    }

    @Test
    public void timeIsOriginalFixTime() {
        FixQueue q = newQueue(new MemStore());
        q.add(1234567890123L, 25.0, 121.0, 5f, 1.0, 0);
        assertEquals(1234567890123L, q.pendingFixes(1).get(0).getTimeMs());
    }

    @Test
    public void encodesE7AndDecimetres() {
        FixQueue q = newQueue(new MemStore());
        q.add(1000, 25.0330, 121.5654, 4.3f, 12.6, 1);
        Mumble.RustpttFix f = q.pendingFixes(1).get(0);
        assertEquals(250330000, f.getLatE7());
        assertEquals(1215654000, f.getLonE7());
        assertEquals(43, f.getAccDm());
        assertEquals(13, f.getAltM());
        assertEquals(1, f.getSource());
    }

    @Test
    public void missingAccuracyAndAltitudeStayUnset() {
        MemStore s = new MemStore();
        FixQueue q = newQueue(s);
        q.add(1000, 25.0, 121.0, null, null, 0);
        Mumble.RustpttFix f = q.pendingFixes(1).get(0);
        assertFalse(f.hasAccDm());
        assertFalse(f.hasAltM());
        FixQueue q2 = newQueue(s);
        assertFalse(q2.pendingFixes(1).get(0).hasAccDm());
    }

    @Test
    public void healthComesFromSupplier() {
        FixQueue q = newQueue(new MemStore());
        assertNull(q.health());
        q.setHealthSupplier(() -> Mumble.RustpttHealth.newBuilder().setBatteryPct(9).build());
        assertEquals(9, q.health().getBatteryPct());
    }

    @Test
    public void outOfOrderSaveExecutionStillPersistsLatestState() {
        MemStore s = new MemStore();
        java.util.ArrayList<Runnable> pending = new java.util.ArrayList<>();
        FixQueue q = new FixQueue(s, pending::add);
        addAt(q, 1000);
        addAt(q, 2000);
        q.onFixAck(q.pendingFixes(1).get(0).getSeq());
        addAt(q, 3000);
        java.util.Collections.reverse(pending);
        for (Runnable r : pending) {
            r.run();
        }
        // Run again so a task queued earlier than the final state is also covered.
        FixQueue q2 = newQueue(s);
        assertEquals(2, q2.size());
        assertEquals(2000L, q2.pendingFixes(2).get(0).getTimeMs());
        addAt(q2, 4000);
        assertEquals(4L, q2.pendingFixes(5).get(2).getSeq());
    }

    @Test
    public void saveRunsOnTheIoExecutor() {
        MemStore s = new MemStore();
        java.util.ArrayList<Runnable> pending = new java.util.ArrayList<>();
        FixQueue q = new FixQueue(s, pending::add);
        addAt(q, 1000);
        assertNull(s.json);
        for (Runnable r : pending) {
            r.run();
        }
        assertTrue(s.json != null && s.json.contains("1000"));
    }
}
