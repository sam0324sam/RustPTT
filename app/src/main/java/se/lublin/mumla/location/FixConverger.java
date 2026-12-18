package se.lublin.mumla.location;

/**
 * Collects GPS fixes and decides when to stop waiting for a better one.
 * Non-GPS sources are accepted immediately. Pure Java, no Android APIs.
 */
public final class FixConverger {
    public static final int SOURCE_GPS = 0;
    public static final float USABLE_ACC_M = 120f;
    public static final float GOOD_ACC_M = 20f;
    public static final long MAX_WAIT_AFTER_USABLE_MS = 8_000L;
    public static final long NO_IMPROVEMENT_MS = 3_000L;

    public enum Decision { KEEP_WAITING, DONE }

    /** altM is null when the fix has no altitude. */
    public record Fix(long timeMs, double lat, double lon, float accM, Double altM, int source) {}

    private final long startMs;
    private Fix best;
    private long firstUsableMs = -1;
    private long lastImprovedMs;

    public FixConverger(long startMs) {
        this.startMs = startMs;
        this.lastImprovedMs = startMs;
    }

    public Decision offer(long nowMs, Fix fix) {
        if (fix.source() != SOURCE_GPS) {
            best = fix;
            return Decision.DONE;
        }
        if (best == null || fix.accM() < best.accM()) {
            best = fix;
            lastImprovedMs = nowMs;
        }
        if (best.accM() <= GOOD_ACC_M) {
            return Decision.DONE;
        }
        if (firstUsableMs < 0 && fix.accM() <= USABLE_ACC_M) {
            firstUsableMs = nowMs;
        }
        if (firstUsableMs < 0) {
            return Decision.KEEP_WAITING;
        }
        if (nowMs - firstUsableMs >= MAX_WAIT_AFTER_USABLE_MS
                || nowMs - lastImprovedMs >= NO_IMPROVEMENT_MS) {
            return Decision.DONE;
        }
        return Decision.KEEP_WAITING;
    }

    /** Most accurate fix seen so far, or null before any offer. */
    public Fix best() {
        return best;
    }
}
