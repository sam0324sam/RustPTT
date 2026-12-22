package se.lublin.mumla.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public class TileArchivesTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static File write(File f, int bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[bytes]);
        }
        return f;
    }

    @Test
    public void missingFilesGiveNull() {
        File dir = tmp.getRoot();
        assertNull(TileArchives.topo(dir));
        assertNull(TileArchives.snow(dir));
    }

    @Test
    public void missingDirectoryGivesNull() {
        File dir = new File(tmp.getRoot(), "no-such-dir");
        assertNull(TileArchives.topo(dir));
        assertNull(TileArchives.snow(dir));
    }

    @Test
    public void nullDirectoryGivesNull() {
        assertNull(TileArchives.topo(null));
        assertNull(TileArchives.snow(null));
    }

    @Test
    public void emptyFilesGiveNull() throws IOException {
        File dir = tmp.getRoot();
        write(new File(dir, TileArchives.TOPO), 0);
        write(new File(dir, TileArchives.SNOW), 0);
        assertNull(TileArchives.topo(dir));
        assertNull(TileArchives.snow(dir));
    }

    @Test
    public void directoryWithArchiveNameGivesNull() throws IOException {
        File dir = tmp.getRoot();
        assertEquals(true, new File(dir, TileArchives.TOPO).mkdir());
        assertNull(TileArchives.topo(dir));
    }

    @Test
    public void nonEmptyTopoIsReturned() throws IOException {
        File dir = tmp.getRoot();
        File topo = write(new File(dir, "topo.mbtiles"), 16);
        assertEquals(topo, TileArchives.topo(dir));
        assertNull(TileArchives.snow(dir));
    }

    @Test
    public void nonEmptySnowIsReturned() throws IOException {
        File dir = tmp.getRoot();
        File snow = write(new File(dir, "snow.mbtiles"), 16);
        assertEquals(snow, TileArchives.snow(dir));
        assertNull(TileArchives.topo(dir));
    }

    @Test
    public void fileNamesAreFixed() {
        assertEquals("topo.mbtiles", TileArchives.TOPO);
        assertEquals("snow.mbtiles", TileArchives.SNOW);
    }
}
