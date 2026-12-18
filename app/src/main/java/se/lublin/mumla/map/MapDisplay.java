package se.lublin.mumla.map;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.protobuf.Mumble;

/** Pure display rules for the map screen: colours, today's track, units. */
public final class MapDisplay {
    /** Stale positions and offline members. */
    public static final int GREY = 0xFF9E9E9E;

    /** Distinct, saturated colours that read well on a topographic base map. */
    static final int[] PALETTE = {
            0xFFE53935, // red
            0xFF1E88E5, // blue
            0xFF43A047, // green
            0xFF8E24AA, // purple
            0xFFFB8C00, // orange
            0xFF00ACC1, // cyan
            0xFFD81B60, // pink
            0xFF6D4C41, // brown
    };

    private MapDisplay() { }

    /** A stable colour per member, shared by the marker and the track. */
    public static int personColor(String name) {
        return PALETTE[Math.floorMod(name == null ? 0 : name.hashCode(), PALETTE.length)];
    }

    /** Coloured only when the member is online and the position is fresh; grey otherwise. */
    public static int markerColor(String name, boolean online, boolean stale) {
        return online && !stale ? personColor(name) : GREY;
    }

    /** The fixes taken on the local calendar day of {@code nowMs}, in the original order. */
    public static List<Mumble.RustpttFix> todaysTrack(List<Mumble.RustpttFix> track, long nowMs, ZoneId zone) {
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        List<Mumble.RustpttFix> out = new ArrayList<>();
        for (Mumble.RustpttFix f : track) {
            if (Instant.ofEpochMilli(f.getTimeMs()).atZone(zone).toLocalDate().equals(today)) {
                out.add(f);
            }
        }
        return out;
    }

    /** Whole seconds left on the locate-now cooldown, rounded up so "0" never shows while disabled. */
    public static int cooldownSeconds(long remainingMs) {
        return remainingMs <= 0 ? 0 : (int) ((remainingMs + 999) / 1000);
    }

    public static double accuracyMeters(Mumble.RustpttFix f) {
        return f.getAccDm() / 10.0;
    }

    public static double degrees(int e7) {
        return e7 / 1e7;
    }
}
