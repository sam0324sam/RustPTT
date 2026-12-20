package se.lublin.mumla.service;

/**
 * Remembers the timezone the IP lookup answered, so the hourly guardian run re-applies it without
 * waking the modem. A new lookup happens only after a network change, once a day, or six hours
 * after a lookup that got no answer. A failed lookup keeps the last good answer.
 */
final class IpTimezoneCache {
    static final long MAX_AGE_MS = 24 * 3_600_000L;
    static final long FAILED_RETRY_MS = 6 * 3_600_000L;

    private String mTimezone;
    private boolean mLookedUp;
    private boolean mLastFailed;
    private long mLookupAtMs;
    private boolean mNetworkChanged;

    synchronized void onNetworkChanged() {
        mNetworkChanged = true;
    }

    /** @param nowMs elapsed-realtime clock */
    synchronized boolean needsLookup(long nowMs) {
        if (!mLookedUp || mNetworkChanged) {
            return true;
        }
        long age = nowMs - mLookupAtMs;
        return age >= (mLastFailed ? FAILED_RETRY_MS : MAX_AGE_MS);
    }

    /** @param timezone the lookup's answer, or null when it got none */
    synchronized void onLookup(long nowMs, String timezone) {
        mLookedUp = true;
        mNetworkChanged = false;
        mLookupAtMs = nowMs;
        mLastFailed = timezone == null;
        if (timezone != null) {
            mTimezone = timezone;
        }
    }

    /** The last good answer, or null when there never was one. */
    synchronized String timezone() {
        return mTimezone;
    }
}
