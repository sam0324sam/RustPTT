package se.lublin.mumla.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

import se.lublin.humla.protobuf.Mumble;

public class LocationBookTest {
    private static Mumble.RustpttFix fix(long seq, long timeMs) {
        return Mumble.RustpttFix.newBuilder().setSeq(seq).setTimeMs(timeMs)
                .setLatE7(250000000).setLonE7(1210000000).build();
    }

    private static Mumble.RustpttMember.Builder member(String name) {
        return Mumble.RustpttMember.newBuilder().setName(name);
    }

    private static Mumble.RustpttLocation msg(Mumble.RustpttLocation.Kind kind,
                                              Mumble.RustpttMember... members) {
        Mumble.RustpttLocation.Builder b = Mumble.RustpttLocation.newBuilder().setKind(kind);
        for (Mumble.RustpttMember m : members) b.addMembers(m);
        return b.build();
    }

    private static Mumble.RustpttLocation snapshot(Mumble.RustpttMember... m) {
        return msg(Mumble.RustpttLocation.Kind.SNAPSHOT, m);
    }

    private static Mumble.RustpttLocation update(Mumble.RustpttMember... m) {
        return msg(Mumble.RustpttLocation.Kind.UPDATE, m);
    }

    private static LocationBook.Person find(LocationBook book, String name) {
        for (LocationBook.Person p : book.people()) {
            if (p.name().equalsIgnoreCase(name)) return p;
        }
        return null;
    }

    @Test
    public void serverChangeClearsBook() {
        LocationBook book = new LocationBook();
        book.setServer("a:64738");
        book.apply(snapshot(member("Amy").setSession(1).build()));
        assertTrue(book.setServer("b:64738"));
        assertTrue(book.people().isEmpty());
    }

    @Test
    public void sameServerKeepsBook() {
        LocationBook book = new LocationBook();
        book.setServer("a:64738");
        book.apply(snapshot(member("Amy").setSession(1).build()));
        assertFalse(book.setServer("a:64738"));
        assertEquals(1, book.people().size());
    }

    @Test
    public void snapshotThenUpdateMerges() {
        LocationBook book = new LocationBook();
        assertTrue(book.apply(snapshot(
                member("Bob").setSession(2).build(),
                member("alice").setSession(1).addTrack(fix(1, 100)).addTrack(fix(2, 200)).build())));
        assertTrue(book.apply(update(member("alice").addTrack(fix(3, 300)).build())));

        List<LocationBook.Person> people = book.people();
        assertEquals(2, people.size());
        assertEquals("alice", people.get(0).name());
        assertEquals("Bob", people.get(1).name());
        assertEquals(3, people.get(0).track().size());
        assertEquals(0, people.get(1).track().size());
        assertNull(people.get(1).lastFix());
    }

    @Test
    public void updateBeforeSnapshotIsKept() {
        LocationBook book = new LocationBook();
        book.apply(update(member("A").addTrack(fix(5, 500)).build()));
        book.apply(snapshot(member("A").addTrack(fix(1, 100)).addTrack(fix(2, 200))
                .addTrack(fix(3, 300)).addTrack(fix(4, 400)).build()));

        LocationBook.Person a = find(book, "A");
        assertEquals(5, a.track().size());
        for (int i = 1; i < a.track().size(); i++) {
            assertTrue(a.track().get(i - 1).timeMs() < a.track().get(i).timeMs());
        }
    }

    @Test
    public void duplicatePointsDeduped() {
        LocationBook book = new LocationBook();
        Mumble.RustpttLocation m = update(member("A").addTrack(fix(1, 100)).build());
        assertTrue(book.apply(m));
        assertFalse(book.apply(m));
        assertEquals(1, find(book, "A").track().size());
    }

    @Test
    public void namesMergeCaseInsensitively() {
        LocationBook book = new LocationBook();
        book.apply(update(member("Hiyoko").addTrack(fix(1, 100)).build()));
        book.apply(update(member("hiyoko").addTrack(fix(2, 200)).build()));

        assertEquals(1, book.people().size());
        assertEquals("hiyoko", book.people().get(0).name());
        assertEquals(2, book.people().get(0).track().size());
    }

    @Test
    public void lateBackfillKeepsOrderAndLatest() {
        LocationBook book = new LocationBook();
        book.apply(update(member("A").addTrack(fix(3, 300)).build()));
        book.apply(update(member("A").addTrack(fix(1, 100)).build()));
        book.apply(update(member("A").addTrack(fix(2, 200)).build()));

        LocationBook.Person a = find(book, "A");
        assertEquals(100, a.track().get(0).timeMs());
        assertEquals(200, a.track().get(1).timeMs());
        assertEquals(300, a.track().get(2).timeMs());
        assertNotNull(a.lastFix());
        assertEquals(300, a.lastFix().timeMs());
    }

    @Test
    public void onlineUpdateWithoutTrackKeepsTrack() {
        LocationBook book = new LocationBook();
        book.apply(snapshot(member("A").setSession(1).setLastSeenMs(1000)
                .addTrack(fix(1, 100)).build()));

        Mumble.RustpttHealth health = Mumble.RustpttHealth.newBuilder().setHeartbeatS(285).build();
        assertTrue(book.apply(update(member("A").setSession(9).setHealth(health).build())));
        LocationBook.Person a = find(book, "A");
        assertEquals(9, a.session());
        assertEquals(1, a.track().size());
        assertEquals(285, a.health().heartbeatS());
        assertEquals(1000, a.lastSeenMs());

        assertTrue(book.apply(update(member("A").setSession(0).build())));
        a = find(book, "A");
        assertEquals(0, a.session());
        assertEquals(1, a.track().size());
        assertNotNull(a.health());
    }

    @Test
    public void olderLastSeenIgnored() {
        LocationBook book = new LocationBook();
        book.apply(update(member("A").setLastSeenMs(2000).build()));
        assertFalse(book.apply(update(member("A").setLastSeenMs(1000).build())));
        assertEquals(2000, find(book, "A").lastSeenMs());
    }

    @Test
    public void trackCappedAt2000DroppingOldest() {
        LocationBook book = new LocationBook();
        Mumble.RustpttMember.Builder m = member("A");
        for (int i = 1; i <= LocationBook.MAX_TRACK + 1; i++) m.addTrack(fix(i, i * 10L));
        book.apply(snapshot(m.build()));

        LocationBook.Person a = find(book, "A");
        assertEquals(LocationBook.MAX_TRACK, a.track().size());
        assertEquals(20, a.track().get(0).timeMs());
        assertEquals((LocationBook.MAX_TRACK + 1) * 10L, a.lastFix().timeMs());
    }

    @Test
    public void otherKindsIgnored() {
        LocationBook book = new LocationBook();
        for (Mumble.RustpttLocation.Kind k : new Mumble.RustpttLocation.Kind[]{
                Mumble.RustpttLocation.Kind.SUBSCRIBE, Mumble.RustpttLocation.Kind.UNSUBSCRIBE,
                Mumble.RustpttLocation.Kind.LOCATE_NOW, Mumble.RustpttLocation.Kind.REPORT_NOW,
                Mumble.RustpttLocation.Kind.KIND_UNSPECIFIED}) {
            assertFalse(book.apply(msg(k, member("A").addTrack(fix(1, 100)).build())));
        }
        assertTrue(book.people().isEmpty());
        assertFalse(book.apply(Mumble.RustpttLocation.getDefaultInstance()));
    }

    @Test
    public void protobufIsConvertedToAppRecords() {
        LocationBook book = new LocationBook();
        Mumble.RustpttFix proto = Mumble.RustpttFix.newBuilder().setSeq(4).setTimeMs(100)
                .setLatE7(251234567).setLonE7(-1215000000).setAccDm(125).setSource(3).build();
        Mumble.RustpttHealth health = Mumble.RustpttHealth.newBuilder()
                .setCharging(false).setTcpRttMs(80).setHeartbeatS(285).build();
        book.apply(update(member("A").addTrack(proto).setHealth(health).build()));

        LocationBook.Person a = find(book, "A");
        assertEquals(new LocationBook.Fix(4, 100, 251234567, -1215000000, 125, 3), a.lastFix());
        assertNull(a.health().batteryPct());
        assertEquals(Boolean.FALSE, a.health().charging());
        assertNull(a.health().usingUdp());
        assertEquals(80, a.health().tcpRttMs());
        assertEquals(285, a.health().heartbeatS());

        assertFalse(book.apply(update(member("A").setHealth(health).build())));
    }
}
