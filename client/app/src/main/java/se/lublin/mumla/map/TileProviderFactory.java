package se.lublin.mumla.map;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;

import org.osmdroid.tileprovider.MapTileProviderBase;
import org.osmdroid.tileprovider.modules.IArchiveFile;
import org.osmdroid.tileprovider.modules.MBTilesFileArchive;
import org.osmdroid.tileprovider.modules.MapTileApproximater;
import org.osmdroid.tileprovider.modules.MapTileDownloader;
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider;
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase;
import org.osmdroid.tileprovider.modules.MapTileSqlCacheProvider;
import org.osmdroid.tileprovider.modules.NetworkAvailabliltyCheck;
import org.osmdroid.tileprovider.modules.SqlTileWriter;
import org.osmdroid.tileprovider.tilesource.ITileSource;
import org.osmdroid.tileprovider.tilesource.TileSourcePolicy;
import org.osmdroid.tileprovider.tilesource.XYTileSource;
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** The map's tile sources and their providers: offline MBTiles first, online fill after. */
final class TileProviderFactory {
    private static final String TAG = "MapFragment";

    private static final int TILE_POLICY = TileSourcePolicy.FLAG_NO_BULK
            | TileSourcePolicy.FLAG_NO_PREVENTIVE
            | TileSourcePolicy.FLAG_USER_AGENT_MEANINGFUL;

    /**
     * MBTilesFileArchive ignores the tile source name, so these names only key the online cache.
     * Rows in the archive are TMS order; MBTilesFileArchive flips them (2^z - 1 - y).
     */
    static final ITileSource TOPO_SOURCE = new XYTileSource("OpenTopoMap", 0, 17, 256, ".png",
            new String[]{
                    "https://a.tile.opentopomap.org/",
                    "https://b.tile.opentopomap.org/",
                    "https://c.tile.opentopomap.org/"},
            "© OpenStreetMap contributors · OpenTopoMap (CC-BY-SA)",
            new TileSourcePolicy(2, TILE_POLICY));
    static final ITileSource SNOW_SOURCE = new XYTileSource("OpenSnowMapPistes", 0, 18, 256, ".png",
            new String[]{"https://tiles.opensnowmap.org/pistes/"},
            "© OpenStreetMap contributors · OpenSnowMap (CC-BY-SA)",
            new TileSourcePolicy(2, TILE_POLICY));

    private TileProviderFactory() { }

    /** Offline archive first, then the online cache, then lower-zoom approximation, then download. */
    static MapTileProviderBase create(Context app, ITileSource source, @Nullable IArchiveFile archive) {
        SimpleRegisterReceiver receiver = new SimpleRegisterReceiver(app);
        List<MapTileModuleProviderBase> modules = new ArrayList<>();
        MapTileApproximater approximater = new MapTileApproximater();
        if (archive != null) {
            MapTileFileArchiveProvider offline =
                    new MapTileFileArchiveProvider(receiver, source, new IArchiveFile[]{archive});
            modules.add(offline);
            approximater.addProvider(offline);
        }
        MapTileSqlCacheProvider cache = new MapTileSqlCacheProvider(receiver, source);
        modules.add(cache);
        approximater.addProvider(cache);
        modules.add(approximater);
        NetworkAvailabliltyCheck network = new NetworkAvailabliltyCheck(app);
        modules.add(new MapTileDownloader(source, new SqlTileWriter(), network));
        return new DowngradeAwareTileProvider(source, receiver,
                modules.toArray(new MapTileModuleProviderBase[0]), network);
    }

    /**
     * Opened directly rather than through ArchiveFileFactory, which instantiates by reflection
     * (a constructor R8 could strip).
     */
    @Nullable
    static IArchiveFile openArchive(@Nullable File file) {
        if (file == null) return null;
        try {
            return MBTilesFileArchive.getDatabaseFileArchive(file);
        } catch (Exception e) {
            Log.w(TAG, "cannot open offline tiles " + file, e);
            return null;
        }
    }

    static void closeArchive(@Nullable IArchiveFile archive) {
        if (archive != null) archive.close();
    }
}
