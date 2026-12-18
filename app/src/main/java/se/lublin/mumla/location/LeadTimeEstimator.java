package se.lublin.mumla.location;

/**
 * Decides how many seconds before a heartbeat the GPS should be switched on.
 * Pure Java, no Android APIs.
 */
public final class LeadTimeEstimator {
    public static final int MIN_LEAD_SECONDS = 20;
    public static final int MAX_LEAD_SECONDS = 75;
    private static final int MARGIN_SECONDS = 5;

    private int leadSeconds;

    public LeadTimeEstimator(boolean radioOnCellular) {
        leadSeconds = radioOnCellular ? 45 : 15;
    }

    public int leadSeconds() {
        return leadSeconds;
    }

    public void onFixTook(int seconds) {
        long next = (long) seconds + MARGIN_SECONDS;
        leadSeconds = (int) Math.max(MIN_LEAD_SECONDS, Math.min(MAX_LEAD_SECONDS, next));
    }

    public void onTimeout() {
        leadSeconds = MAX_LEAD_SECONDS;
    }
}
