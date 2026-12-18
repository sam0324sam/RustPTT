package se.lublin.mumla.map;

import androidx.annotation.Nullable;

import org.osmdroid.tileprovider.IRegisterReceiver;
import org.osmdroid.tileprovider.MapTileProviderArray;
import org.osmdroid.tileprovider.modules.INetworkAvailablityCheck;
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase;
import org.osmdroid.tileprovider.tilesource.ITileSource;
import org.osmdroid.util.MapTileIndex;

/**
 * A {@link MapTileProviderArray} with osmdroid's {@code MapTileProviderBasic.isDowngradedMode}
 * (6.1.20): while offline, or at a zoom no downloading module serves, a scaled or expired tile
 * already in memory is good enough. Without it every such tile reruns the whole module chain
 * (archive, cache, approximation) on every redraw.
 */
final class DowngradeAwareTileProvider extends MapTileProviderArray {
    @Nullable
    private final INetworkAvailablityCheck network;

    DowngradeAwareTileProvider(ITileSource source, IRegisterReceiver receiver,
                               MapTileModuleProviderBase[] modules,
                               @Nullable INetworkAvailablityCheck network) {
        super(source, receiver, modules);
        this.network = network;
    }

    @Override
    protected boolean isDowngradedMode(long mapTileIndex) {
        boolean offline = (network != null && !network.getNetworkAvailable()) || !useDataConnection();
        int zoomMin = -1;
        int zoomMax = -1;
        if (!offline) {
            for (MapTileModuleProviderBase provider : mTileProviderList) {
                if (!provider.getUsesDataConnection()) continue;
                int min = provider.getMinimumZoomLevel();
                if (zoomMin == -1 || zoomMin > min) zoomMin = min;
                int max = provider.getMaximumZoomLevel();
                if (zoomMax == -1 || zoomMax < max) zoomMax = max;
            }
        }
        return isDowngraded(offline, MapTileIndex.getZoom(mapTileIndex), zoomMin, zoomMax);
    }

    /**
     * @param zoomMin lowest zoom any downloading module serves, -1 if none
     * @param zoomMax highest zoom any downloading module serves, -1 if none
     */
    static boolean isDowngraded(boolean offline, int zoom, int zoomMin, int zoomMax) {
        if (offline) return true;
        if (zoomMin == -1 || zoomMax == -1) return true;
        return zoom < zoomMin || zoom > zoomMax;
    }
}
