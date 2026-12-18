package se.lublin.mumla.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;

import se.lublin.humla.protobuf.Mumble;

public class PresenceRulesTest {
    private static final long NOW = 1_800_000_000_000L;

    private static LocationBook.Person person(int session, long lastSeen, Integer heartbeat) {
        Mumble.RustpttHealth health = null;
        if (heartbeat != null) {
            health = Mumble.RustpttHealth.newBuilder().setHeartbeatS(heartbeat).build();
        }
        return new LocationBook.Person("A", session, lastSeen, health, Collections.emptyList(), null);
    }

    private static Mumble.RustpttFix fix(long timeMs, int source) {
        return Mumble.RustpttFix.newBuilder().setTimeMs(timeMs).setSource(source).build();
    }

    @Test
    public void onlineWithinTwoHeartbeats() {
        assertTrue(PresenceRules.isOnline(person(7, NOW - 570_000, 285), NOW));
        assertFalse(PresenceRules.isOnline(person(7, NOW - 570_001, 285), NOW));
    }

    @Test
    public void sessionZeroIsOffline() {
        assertFalse(PresenceRules.isOnline(person(0, NOW, 285), NOW));
    }

    @Test
    public void missingHeartbeatUsesTenMinutes() {
        assertTrue(PresenceRules.isOnline(person(7, NOW - 600_000, null), NOW));
        assertFalse(PresenceRules.isOnline(person(7, NOW - 600_001, null), NOW));
        assertTrue(PresenceRules.isOnline(person(7, NOW - 600_000, 0), NOW));
        assertFalse(PresenceRules.isOnline(person(7, NOW - 600_001, 0), NOW));
    }

    @Test
    public void staleAfter35Minutes() {
        assertFalse(PresenceRules.isPositionStale(fix(NOW - 35 * 60_000L, 0), NOW));
        assertTrue(PresenceRules.isPositionStale(fix(NOW - 35 * 60_000L - 1, 0), NOW));
    }

    @Test
    public void lastKnownSourceIsStale() {
        assertTrue(PresenceRules.isPositionStale(fix(NOW - 60_000, 2), NOW));
    }

    @Test
    public void nullFixIsStale() {
        assertTrue(PresenceRules.isPositionStale(null, NOW));
    }

    @Test
    public void ageUnits() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long noon = ZonedDateTime.of(2026, 12, 19, 12, 0, 0, 0, zone).toInstant().toEpochMilli();

        assertEquals(PresenceRules.AgeUnit.JUST_NOW, PresenceRules.age(noon - 59_000, noon, zone).unit());

        PresenceRules.Age m = PresenceRules.age(noon - 5 * 60_000L, noon, zone);
        assertEquals(PresenceRules.AgeUnit.MINUTES, m.unit());
        assertEquals(5, m.value());

        PresenceRules.Age h = PresenceRules.age(noon - 3 * 3_600_000L, noon, zone);
        assertEquals(PresenceRules.AgeUnit.HOURS, h.unit());
        assertEquals(3, h.value());

        long yesterday2300 = ZonedDateTime.of(2026, 12, 18, 23, 0, 0, 0, zone).toInstant().toEpochMilli();
        long today0100 = ZonedDateTime.of(2026, 12, 19, 1, 0, 0, 0, zone).toInstant().toEpochMilli();
        PresenceRules.Age d = PresenceRules.age(yesterday2300, today0100, zone);
        assertEquals(PresenceRules.AgeUnit.DATE, d.unit());
        assertEquals(LocalDateTime.of(2026, 12, 18, 23, 0), d.at());
    }
}
