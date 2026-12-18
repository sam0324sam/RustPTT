package se.lublin.mumla.map;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import se.lublin.humla.protobuf.Mumble;

/** Decides whether a member is online and whether a position is stale. */
public final class PresenceRules {
    public static final long DEFAULT_PRESENCE_MS = 600_000;
    public static final long STALE_MS = 35 * 60_000L;
    public static final int SOURCE_LAST_KNOWN = 2;

    public enum AgeUnit { JUST_NOW, MINUTES, HOURS, DATE }

    /** {@code value} is the minute or hour count; {@code at} is local time, set for every unit. */
    public record Age(AgeUnit unit, long value, LocalDateTime at) { }

    private PresenceRules() { }

    public static boolean isOnline(LocationBook.Person p, long nowMs) {
        if (p.session() == 0) return false;
        long windowMs = DEFAULT_PRESENCE_MS;
        if (p.health() != null && p.health().getHeartbeatS() > 0) {
            windowMs = 2 * 1000L * p.health().getHeartbeatS();
        }
        return nowMs - p.lastSeenMs() <= windowMs;
    }

    public static boolean isPositionStale(Mumble.RustpttFix f, long nowMs) {
        if (f == null) return true;
        return f.getSource() == SOURCE_LAST_KNOWN || nowMs - f.getTimeMs() > STALE_MS;
    }

    public static Age age(long fixTimeMs, long nowMs, ZoneId zone) {
        LocalDateTime at = LocalDateTime.ofInstant(Instant.ofEpochMilli(fixTimeMs), zone);
        LocalDateTime now = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone);
        long diffMs = nowMs - fixTimeMs;
        if (diffMs < 60_000) return new Age(AgeUnit.JUST_NOW, 0, at);
        if (diffMs < 3_600_000) return new Age(AgeUnit.MINUTES, diffMs / 60_000, at);
        if (diffMs < 86_400_000 && at.toLocalDate().equals(now.toLocalDate())) {
            return new Age(AgeUnit.HOURS, diffMs / 3_600_000, at);
        }
        return new Age(AgeUnit.DATE, 0, at);
    }
}
