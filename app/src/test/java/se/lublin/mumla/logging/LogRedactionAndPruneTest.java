package se.lublin.mumla.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Moved from ServerConfigFileManagerTest when the logging classes got their own package. */
public class LogRedactionAndPruneTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void redactSensitiveMasksTokensAndPasswordsInLogs() {
        String raw = "POST /log Authorization: superSecret123456 \"authToken\":\"tok999\" password=myPass";
        String redacted = RemoteLogUploader.redactSensitive(raw);

        assertFalse(redacted.contains("superSecret123456"));
        assertFalse(redacted.contains("tok999"));
        assertFalse(redacted.contains("myPass"));
        assertTrue(redacted.contains("[REDACTED]"));
    }

    @Test
    public void crashLogPrunePreservesEarliestRootCauseAndLatestFour() throws Exception {
        File dir = tempFolder.newFolder("crashes");
        for (int i = 1; i <= 7; i++) {
            File f = new File(dir, "crash_000" + i + ".log");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(("crash " + i).getBytes(StandardCharsets.UTF_8));
            }
        }

        CrashLogHandler.pruneCrashFiles(dir, 5);

        File[] remaining = dir.listFiles();
        assertEquals(5, remaining.length);
        Arrays.sort(remaining, (a, b) -> a.getName().compareTo(b.getName()));
        // Keeps crash_0001 (earliest root cause) + crash_0004..0007 (latest 4)
        assertEquals("crash_0001.log", remaining[0].getName());
        assertEquals("crash_0004.log", remaining[1].getName());
        assertEquals("crash_0005.log", remaining[2].getName());
        assertEquals("crash_0006.log", remaining[3].getName());
        assertEquals("crash_0007.log", remaining[4].getName());
    }
}
