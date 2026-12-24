package se.lublin.mumla.update;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class SelfInstallerTest {
    private static final String OWN = "se.lublin.mumla";
    private static final String ABC_SHA =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    // --- what may be installed without asking ---

    @Test
    public void aNewerVersionOfThisAppMayBeInstalled() {
        assertEquals(SelfInstaller.Archive.OK, SelfInstaller.checkArchive(OWN, 100, OWN, 101));
    }

    @Test
    public void theSameOrAnOlderVersionIsRefusedWhateverTheServerSaidItWas() {
        assertEquals(SelfInstaller.Archive.REFUSED, SelfInstaller.checkArchive(OWN, 100, OWN, 100));
        assertEquals(SelfInstaller.Archive.REFUSED, SelfInstaller.checkArchive(OWN, 100, OWN, 99));
    }

    @Test
    public void anotherAppIsRefused() {
        assertEquals(SelfInstaller.Archive.REFUSED, SelfInstaller.checkArchive(OWN, 100, "com.other", 101));
    }

    @Test
    public void anUnreadableArchiveIsLeftToTheSystemInstaller() {
        assertEquals(SelfInstaller.Archive.UNREADABLE, SelfInstaller.checkArchive(OWN, 100, null, 0));
    }

    // --- the bytes handed to the system are the ones that were verified ---

    @Test
    public void copyWritesEverythingWhenTheHashMatches() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SelfInstaller.copyVerified(in("abc"), out, ABC_SHA);
        assertArrayEquals("abc".getBytes(StandardCharsets.US_ASCII), out.toByteArray());
    }

    @Test(expected = SelfInstaller.HashMismatchException.class)
    public void copyFailsWhenTheFileChangedAfterItWasVerified() throws IOException {
        SelfInstaller.copyVerified(in("abd"), new ByteArrayOutputStream(), ABC_SHA);
    }

    private static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.US_ASCII));
    }

    // --- one fallback per session ---

    @Test
    public void aSessionIsSettledOnlyOnce() {
        SelfInstaller.Settled settled = new SelfInstaller.Settled();
        assertTrue(settled.settle(7));
        assertFalse(settled.settle(7)); // abandoning a session reports a second failure for it
        assertTrue(settled.settle(8));
    }

    // --- when to start ---

    @Test
    public void startsAfterAQuietSpell() {
        InstallGate gate = new InstallGate(0);
        assertFalse(gate.mayStart(0, false, false));
        assertFalse(gate.mayStart(InstallGate.QUIET_MS - 1, false, false));
        assertTrue(gate.mayStart(InstallGate.QUIET_MS, false, false));
    }

    @Test
    public void talkingRestartsTheQuietSpell() {
        InstallGate gate = new InstallGate(0);
        gate.mayStart(0, false, false);
        assertFalse(gate.mayStart(4_000, false, true));
        assertFalse(gate.mayStart(5_000, false, false));
        assertFalse(gate.mayStart(5_000 + InstallGate.QUIET_MS - 1, false, false));
        assertTrue(gate.mayStart(5_000 + InstallGate.QUIET_MS, false, false));
    }

    @Test
    public void neverStartsWhileThisRadioTalksOrIsLocked() {
        InstallGate gate = new InstallGate(0);
        assertFalse(gate.mayStart(InstallGate.MAX_REMOTE_WAIT_MS * 10, true, false));
        assertFalse(gate.mayStart(InstallGate.MAX_REMOTE_WAIT_MS * 10 + 1_000, true, true));
    }

    @Test
    public void aSpeakerWhoNeverStopsDoesNotBlockTheUpdateForever() {
        InstallGate gate = new InstallGate(0);
        assertFalse(gate.mayStart(InstallGate.MAX_REMOTE_WAIT_MS - 1, false, true));
        assertFalse(gate.mayStart(InstallGate.MAX_REMOTE_WAIT_MS, false, true));
        assertTrue(gate.mayStart(InstallGate.MAX_REMOTE_WAIT_MS + InstallGate.QUIET_MS, false, true));
    }
}
