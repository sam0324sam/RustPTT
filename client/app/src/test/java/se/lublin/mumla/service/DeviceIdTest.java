package se.lublin.mumla.service;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class DeviceIdTest {
    @Rule
    public final TemporaryFolder mTmp = new TemporaryFolder();

    @Test
    public void createdOnceThenReadBack() throws Exception {
        File file = new File(mTmp.getRoot(), "device_id");
        String id = DeviceId.loadOrCreate(file);
        assertTrue(id, id.matches("[0-9a-f]{32}"));
        assertEquals(id, DeviceId.loadOrCreate(file));
        assertArrayEquals("no temporary file is left", new String[]{"device_id"}, mTmp.getRoot().list());
    }

    @Test
    public void everyInstallGetsItsOwn() throws Exception {
        assertNotEquals(DeviceId.loadOrCreate(new File(mTmp.newFolder(), "device_id")),
                DeviceId.loadOrCreate(new File(mTmp.newFolder(), "device_id")));
    }

    @Test
    public void aDamagedFileIsReplaced() throws Exception {
        File file = new File(mTmp.getRoot(), "device_id");
        Files.write(file.toPath(), "abc".getBytes(StandardCharsets.UTF_8));
        String id = DeviceId.loadOrCreate(file);
        assertTrue(id.matches("[0-9a-f]{32}"));
        assertEquals(id, DeviceId.loadOrCreate(file));
    }

    @Test
    public void anUnreadableFileIsNeverReplaced() throws Exception {
        File file = mTmp.newFolder("device_id"); // exists, and reading it fails
        assertTrue(DeviceId.loadOrCreate(file).matches("[0-9a-f]{32}"));
        assertTrue(file.isDirectory());
        assertArrayEquals(new String[]{"device_id"}, mTmp.getRoot().list());
    }

    @Test
    public void anUnwritableFolderStillGivesAValidId() {
        File file = new File(new File(mTmp.getRoot(), "missing"), "device_id");
        assertTrue(DeviceId.loadOrCreate(file).matches("[0-9a-f]{32}"));
        assertFalse(file.exists());
    }
}
