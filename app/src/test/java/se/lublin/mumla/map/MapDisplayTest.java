package se.lublin.mumla.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import se.lublin.humla.protobuf.Mumble;

public class MapDisplayTest {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private static long at(int day, int hour, int minute) {
        return ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, TAIPEI).toInstant().toEpochMilli();
    }

    private static Mumble.RustpttFix fix(long timeMs) {
        return Mumble.RustpttFix.newBuilder().setTimeMs(timeMs).build();
    }

    @Test
    public void freshAndOnlineUsesThePersonColour() {
        assertEquals(MapDisplay.personColor("Hiyoko"), MapDisplay.markerColor("Hiyoko", true, false));
        assertNotEquals(MapDisplay.GREY, MapDisplay.markerColor("Hiyoko", true, false));
    }

    @Test
    public void staleOrOfflineIsGrey() {
        assertEquals(MapDisplay.GREY, MapDisplay.markerColor("Hiyoko", true, true));
        assertEquals(MapDisplay.GREY, MapDisplay.markerColor("Hiyoko", false, false));
        assertEquals(MapDisplay.GREY, MapDisplay.markerColor("Hiyoko", false, true));
    }

    @Test
    public void personColourIsStableAndOpaque() {
        int c = MapDisplay.personColor("Sam");
        assertEquals(c, MapDisplay.personColor("Sam"));
        assertEquals(0xFF, (c >>> 24) & 0xFF);
        // Names whose hashCode is negative must still map into the palette.
        assertTrue(Arrays.stream(MapDisplay.PALETTE).anyMatch(p -> p == MapDisplay.personColor("polygenelubricants")));
    }

    @Test
    public void todaysTrackKeepsOnlyLocalToday() {
        long now = at(19, 10, 0);
        List<Mumble.RustpttFix> track = Arrays.asList(
                fix(at(18, 23, 59)), fix(at(19, 0, 0)), fix(at(19, 9, 30)));
        List<Mumble.RustpttFix> today = MapDisplay.todaysTrack(track, now, TAIPEI);
        assertEquals(2, today.size());
        assertEquals(at(19, 0, 0), today.get(0).getTimeMs());
        assertEquals(at(19, 9, 30), today.get(1).getTimeMs());
    }

    @Test
    public void todaysTrackOfEmptyIsEmpty() {
        assertTrue(MapDisplay.todaysTrack(Collections.emptyList(), at(19, 10, 0), TAIPEI).isEmpty());
    }

    @Test
    public void cooldownSecondsRoundsUp() {
        assertEquals(0, MapDisplay.cooldownSeconds(0));
        assertEquals(1, MapDisplay.cooldownSeconds(1));
        assertEquals(42, MapDisplay.cooldownSeconds(41_001));
        assertEquals(60, MapDisplay.cooldownSeconds(60_000));
    }

    @Test
    public void accuracyIsDecimetresToMetres() {
        assertEquals(12.5, MapDisplay.accuracyMeters(Mumble.RustpttFix.newBuilder().setAccDm(125).build()), 1e-9);
    }

    @Test
    public void degreesFromE7() {
        assertEquals(40.9712345, MapDisplay.degrees(409712345), 1e-9);
        assertEquals(-0.0000001, MapDisplay.degrees(-1), 1e-12);
    }
}
