package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.protobuf.Mumble;

public class RustpttPingAttacherTest {
    private static final class FakeProvider implements RustpttPingPayloadProvider {
        final List<Mumble.RustpttFix> fixes = new ArrayList<>();
        long lastAck = -1;

        FakeProvider(int n) {
            for (int i = 1; i <= n; i++) {
                fixes.add(Mumble.RustpttFix.newBuilder().setSeq(i).setTimeMs(1000L + i).build());
            }
        }

        @Override
        public List<Mumble.RustpttFix> pendingFixes(int max) {
            return new ArrayList<>(fixes.subList(0, Math.min(max, fixes.size())));
        }

        @Override
        public Mumble.RustpttHealth health() {
            return Mumble.RustpttHealth.newBuilder().setBatteryPct(77).build();
        }

        @Override
        public void onFixAck(long ackSeq) {
            lastAck = ackSeq;
        }
    }

    @Test
    public void attachesAtMostFiftyFixesInOrder() {
        RustpttPingAttacher a = new RustpttPingAttacher(new FakeProvider(80));
        Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
        a.attach(b);
        assertEquals(50, b.getRustpttFixesCount());
        for (int i = 0; i < 50; i++) {
            assertEquals(i + 1, b.getRustpttFixes(i).getSeq());
        }
        assertTrue(b.hasRustpttHealth());
        assertEquals(77, b.getRustpttHealth().getBatteryPct());
    }

    @Test
    public void ackRemovesThroughProvider() {
        FakeProvider p = new FakeProvider(3);
        RustpttPingAttacher a = new RustpttPingAttacher(p);
        a.attach(Mumble.Ping.newBuilder());
        a.onPong(Mumble.Ping.newBuilder().setRustpttFixAck(42).build());
        assertEquals(42, p.lastAck);
    }

    @Test
    public void stopsAttachingAfterThreeUnackedPings() {
        RustpttPingAttacher a = new RustpttPingAttacher(new FakeProvider(5));
        for (int i = 0; i < 3; i++) {
            assertFalse(a.fixesSuspended());
            Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
            a.attach(b);
            assertEquals(5, b.getRustpttFixesCount());
        }
        Mumble.Ping.Builder fourth = Mumble.Ping.newBuilder();
        a.attach(fourth);
        assertEquals(0, fourth.getRustpttFixesCount());
        assertTrue(a.fixesSuspended());
        assertTrue(fourth.hasRustpttHealth());

        a.reset();
        assertFalse(a.fixesSuspended());
        Mumble.Ping.Builder after = Mumble.Ping.newBuilder();
        a.attach(after);
        assertEquals(5, after.getRustpttFixesCount());
    }

    @Test
    public void ackResetsTheUnackedCounter() {
        RustpttPingAttacher a = new RustpttPingAttacher(new FakeProvider(5));
        for (int i = 0; i < 3; i++) {
            a.attach(Mumble.Ping.newBuilder());
        }
        a.onPong(Mumble.Ping.newBuilder().setRustpttFixAck(1).build());
        Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
        a.attach(b);
        assertEquals(5, b.getRustpttFixesCount());
    }

    @Test
    public void pingWithoutFixesDoesNotCountTowardSuspension() {
        FakeProvider p = new FakeProvider(0);
        RustpttPingAttacher a = new RustpttPingAttacher(p);
        for (int i = 0; i < 10; i++) {
            Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
            a.attach(b);
            assertEquals(0, b.getRustpttFixesCount());
            assertTrue(b.hasRustpttHealth());
        }
        assertFalse(a.fixesSuspended());
        p.fixes.add(Mumble.RustpttFix.newBuilder().setSeq(1).build());
        Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
        a.attach(b);
        assertEquals(1, b.getRustpttFixesCount());
    }
}
