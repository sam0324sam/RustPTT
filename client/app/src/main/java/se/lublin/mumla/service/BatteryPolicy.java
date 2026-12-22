package se.lublin.mumla.service;

/**
 * The battery levels (percent, not charging) at which the app changes behaviour, in one place.
 */
public final class BatteryPolicy {
    private BatteryPolicy() {
    }

    /** At or below: the hardware LED shows low battery. */
    public static final int LED_LOW_PERCENT = 15;
    /** At or below: location beacons slow to the low-battery interval. */
    public static final int BEACON_LOW_PERCENT = 20;
    /**
     * At or below: critical. Beacons slow to the critical interval and the spoken battery warning
     * is announced at once instead of after the debounce.
     */
    public static final int CRITICAL_PERCENT = 10;
    /** At or below: an unplug announces the level at once instead of waiting for it to settle. */
    public static final int UNPLUG_ANNOUNCE_PERCENT = 20;

    /** True when the hardware LED should show low battery (an unknown level of 0 does not count). */
    public static boolean isLedLow(int percent, boolean charging) {
        return percent > 0 && percent <= LED_LOW_PERCENT && !charging;
    }

    public static boolean isBeaconLow(int percent, boolean charging) {
        return !charging && percent <= BEACON_LOW_PERCENT;
    }

    public static boolean isCritical(int percent, boolean charging) {
        return !charging && percent <= CRITICAL_PERCENT;
    }
}
