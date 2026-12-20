package se.lublin.mumla.service;

/**
 * Decides whether a PTT press may talk at once or must first check the server is still there.
 * UDP voice to a dead server fails silently, and a 4G radio's heartbeat is minutes apart, so a
 * press after a quiet spell could "talk" into nothing. If the server sent anything in the last
 * {@link #FRESH_WINDOW_MS}, the press is granted at once; otherwise it pings and waits up to
 * {@link #PROBE_TIMEOUT_MS}. Once the server has been found down, every press checks first until
 * the connection is synchronized again.
 */
public final class PttLivenessGate {
    public static final long FRESH_WINDOW_MS = 10_000L;
    public static final long PROBE_TIMEOUT_MS = 2_000L;

    private boolean mServerDownConfirmed;

    /** @param msSinceServerData from HumlaConnection#getMsSinceServerData() */
    public boolean needsProbe(long msSinceServerData) {
        return mServerDownConfirmed || msSinceServerData > FRESH_WINDOW_MS;
    }

    /** A probe went unanswered, or a press found no connection. */
    public void onServerDown() {
        mServerDownConfirmed = true;
    }

    /** A probe was answered, or the connection synchronized again. */
    public void onServerAlive() {
        mServerDownConfirmed = false;
    }

    public boolean isServerDownConfirmed() {
        return mServerDownConfirmed;
    }
}
