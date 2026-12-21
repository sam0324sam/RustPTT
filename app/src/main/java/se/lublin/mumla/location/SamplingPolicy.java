package se.lublin.mumla.location;

/**
 * Gate for starting a GPS sample. The backoff / Wi-Fi / low-battery / stationary
 * rules live in BeaconState (service) and arrive here as {@code nextAllowedMs}.
 */
public final class SamplingPolicy {
    public static final long MIN_INTERVAL_MS = 60_000L;

    public boolean shouldSample(long nowMs, long lastSampleMs, long nextAllowedMs,
                                boolean reportNow) {
        if (reportNow) {
            return true;
        }
        if (nowMs - lastSampleMs < MIN_INTERVAL_MS) {
            return false;
        }
        return nowMs >= nextAllowedMs;
    }
}
