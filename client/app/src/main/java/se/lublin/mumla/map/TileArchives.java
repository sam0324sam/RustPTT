package se.lublin.mumla.map;

import java.io.File;

/**
 * Locates the offline tile archives pushed to the phone before a trip
 * ({@code getExternalFilesDir(null)/tiles/}). MBTiles rows are TMS order.
 */
public final class TileArchives {
    public static final String TOPO = "topo.mbtiles";
    public static final String SNOW = "snow.mbtiles";

    private TileArchives() { }

    /** The OpenTopoMap archive, or null when it is missing or empty. */
    public static File topo(File tilesDir) {
        return usable(tilesDir, TOPO);
    }

    /** The OpenSnowMap pistes archive, or null when it is missing or empty. */
    public static File snow(File tilesDir) {
        return usable(tilesDir, SNOW);
    }

    private static File usable(File dir, String name) {
        if (dir == null) return null;
        File f = new File(dir, name);
        return f.isFile() && f.length() > 0 ? f : null;
    }
}
