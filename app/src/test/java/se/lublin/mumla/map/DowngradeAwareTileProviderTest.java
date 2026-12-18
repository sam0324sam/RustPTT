package se.lublin.mumla.map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DowngradeAwareTileProviderTest {
    @Test
    public void offlineKeepsWhatever() {
        assertTrue(DowngradeAwareTileProvider.isDowngraded(true, 12, 0, 17));
    }

    @Test
    public void onlineInsideDownloadRangeAsksAgain() {
        assertFalse(DowngradeAwareTileProvider.isDowngraded(false, 0, 0, 17));
        assertFalse(DowngradeAwareTileProvider.isDowngraded(false, 12, 0, 17));
        assertFalse(DowngradeAwareTileProvider.isDowngraded(false, 17, 0, 17));
    }

    @Test
    public void onlineOutsideDownloadRangeKeepsScaledTile() {
        // OpenTopoMap stops at 17 while the map zooms to 18.
        assertTrue(DowngradeAwareTileProvider.isDowngraded(false, 18, 0, 17));
        assertTrue(DowngradeAwareTileProvider.isDowngraded(false, 2, 3, 17));
    }

    @Test
    public void noDownloadingModuleKeepsWhatever() {
        assertTrue(DowngradeAwareTileProvider.isDowngraded(false, 12, -1, -1));
    }
}
