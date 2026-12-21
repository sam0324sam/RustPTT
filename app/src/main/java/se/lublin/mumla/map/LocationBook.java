package se.lublin.mumla.map;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import se.lublin.humla.protobuf.Mumble;

/**
 * Everyone's latest state and track, merged from server SNAPSHOT and UPDATE messages.
 * A SNAPSHOT never replaces; it merges, because an UPDATE can arrive first. Protobuf messages are
 * converted to {@link Fix} and {@link Health} here, once; the map never sees them.
 */
public final class LocationBook {
    public static final int MAX_TRACK = 2000;

    public record Person(String name, int session, long lastSeenMs,
                         Health health /* nullable */,
                         List<Fix> track /* ascending timeMs */,
                         Fix lastFix /* newest timeMs, nullable */) { }

    /**
     * One position of a member. {@code latE7}/{@code lonE7}: WGS-84 degrees x 1e7; {@code accDm}:
     * horizontal accuracy in decimetres (0 = unknown); {@code source}: 0 GPS, 1 coarse GPS,
     * 2 last known, 3 Wi-Fi stationary.
     */
    public record Fix(long seq, long timeMs, int latE7, int lonE7, int accDm, int source) {
        static Fix of(Mumble.RustpttFix f) {
            return new Fix(f.getSeq(), f.getTimeMs(), f.getLatE7(), f.getLonE7(), f.getAccDm(), f.getSource());
        }
    }

    /** A member's last health report. Null components were not reported. */
    public record Health(Integer batteryPct, Boolean charging, Boolean usingUdp, int uptimeS, int pttLatencyMs,
                         int tcpRttMs, int udpRttMs, int reconnects, int heartbeatS /* 0 = unknown */) {
        static Health of(Mumble.RustpttHealth h) {
            return new Health(h.hasBatteryPct() ? h.getBatteryPct() : null,
                    h.hasCharging() ? h.getCharging() : null,
                    h.hasUsingUdp() ? h.getUsingUdp() : null,
                    h.getUptimeS(), h.getPttLatencyMs(), h.getTcpRttMs(), h.getUdpRttMs(), h.getReconnects(),
                    h.getHeartbeatS());
        }
    }

    private static final Comparator<Fix> BY_TIME =
            Comparator.comparingLong(Fix::timeMs).thenComparingLong(Fix::seq);

    private static final class Entry {
        String name;
        int session;
        long lastSeenMs;
        Health health;
        final ArrayList<Fix> track = new ArrayList<>();
    }

    private final Map<String, Entry> entries = new HashMap<>();
    private String serverKey;

    /**
     * Records which server the data belongs to. A different key (the first call counts) drops
     * everything so another server's people and tracks never mix in.
     *
     * @return true if entries were cleared.
     */
    public synchronized boolean setServer(String serverKey) {
        if (Objects.equals(this.serverKey, serverKey)) {
            return false;
        }
        this.serverKey = serverKey;
        if (entries.isEmpty()) {
            return false;
        }
        entries.clear();
        return true;
    }

    /** Merges a SNAPSHOT or UPDATE. Returns true if anything changed; other kinds return false. */
    public synchronized boolean apply(Mumble.RustpttLocation m) {
        if (!m.hasKind()) return false;
        if (m.getKind() != Mumble.RustpttLocation.Kind.SNAPSHOT
                && m.getKind() != Mumble.RustpttLocation.Kind.UPDATE) {
            return false;
        }
        boolean changed = false;
        for (Mumble.RustpttMember member : m.getMembersList()) {
            if (mergeMember(member)) changed = true;
        }
        return changed;
    }

    private boolean mergeMember(Mumble.RustpttMember m) {
        if (!m.hasName() || m.getName().isEmpty()) return false;
        String key = m.getName().toLowerCase(Locale.ROOT);
        Entry e = entries.get(key);
        boolean changed = false;
        if (e == null) {
            e = new Entry();
            e.name = m.getName();
            entries.put(key, e);
            changed = true;
        } else if (!e.name.equals(m.getName())) {
            e.name = m.getName();
            changed = true;
        }
        if (m.hasSession() && e.session != m.getSession()) {
            e.session = m.getSession();
            changed = true;
        }
        if (m.hasLastSeenMs() && m.getLastSeenMs() > e.lastSeenMs) {
            e.lastSeenMs = m.getLastSeenMs();
            changed = true;
        }
        if (m.hasHealth()) {
            Health health = Health.of(m.getHealth());
            if (!health.equals(e.health)) {
                e.health = health;
                changed = true;
            }
        }
        if (mergeTrack(e, m.getTrackList())) changed = true;
        return changed;
    }

    private static boolean mergeTrack(Entry e, List<Mumble.RustpttFix> incoming) {
        boolean added = false;
        for (Mumble.RustpttFix proto : incoming) {
            Fix f = Fix.of(proto);
            int idx = Collections.binarySearch(e.track, f, BY_TIME);
            if (idx >= 0) continue;
            // Already full and older than everything kept: it would be dropped at once.
            if (e.track.size() >= MAX_TRACK && -idx - 1 == 0) continue;
            e.track.add(-idx - 1, f);
            added = true;
        }
        int excess = e.track.size() - MAX_TRACK;
        if (excess > 0) {
            e.track.subList(0, excess).clear();
        }
        return added;
    }

    /** Immutable snapshot sorted by name, case-insensitive. */
    public synchronized List<Person> people() {
        List<Person> out = new ArrayList<>(entries.size());
        for (Entry e : entries.values()) {
            List<Fix> track = List.copyOf(e.track);
            Fix last = track.isEmpty() ? null : track.get(track.size() - 1);
            out.add(new Person(e.name, e.session, e.lastSeenMs, e.health, track, last));
        }
        out.sort(Comparator.comparing(p -> p.name().toLowerCase(Locale.ROOT)));
        return Collections.unmodifiableList(out);
    }
}
