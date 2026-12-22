package se.lublin.mumla.telemetry;

/**
 * Every telemetry event code, counter and latency name the app records, in one place. The strings
 * are what the server and its dashboards see: never rename one.
 */
public final class TelemetryCodes {
    private TelemetryCodes() {
    }

    // Event codes (TelemetryStore.recordEvent).
    /** UI: a screen action failed or was deferred (arg1 identifies the site: 1 drawer, 10 settings, 20 service start). */
    public static final String UI_ACTION_FAILED = "UI-501";
    /** UI: permissions granted but no server was pending. */
    public static final String UI_NO_PENDING_SERVER = "UI-502";
    /** UI: the on-screen PTT button misbehaved (1 no TALKING feedback, 2 touch cancelled). */
    public static final String UI_PTT_BUTTON_ANOMALY = "UI-503";
    /** UI: the pocket-lock wake lock failed (1 acquire, 2 release). */
    public static final String UI_POCKET_LOCK_WAKELOCK = "UI-505";
    /** UI: server info ping failed. */
    public static final String UI_SERVER_INFO_FAILED = "UI-506";
    /** Network: disconnected (arg1 = reason ordinal, arg2 = reconnecting). */
    public static final String NET_DISCONNECTED = "NET-101";
    public static final String PTT_REJECT_NOT_CONNECTED = "PTT-301";
    public static final String PTT_REJECT_FLOOR_BUSY = "PTT-302";
    public static final String PTT_FLOOR_YIELD = "PTT-303";
    public static final String PTT_TOT_CUTOFF = "PTT-304";
    /** The logcat PTT key monitor restarted. */
    public static final String PTT_KEY_MONITOR_RESTART = "PTT-305";
    public static final String PTT_DUPLICATE = "PTT-306";
    public static final String EVENT_SYS_CRASH = "SYS-401";
    public static final String EVENT_SYS_DIRTY_EXIT = "SYS-402";
    public static final String EVENT_SYS_MAIN_LOOPER_STALL = "SYS-403";
    public static final String EVENT_SYS_GPS_TIMEOUT = "SYS-404";
    public static final String EVENT_SYS_FGS_FALLBACK = "SYS-406";

    // Counters (TelemetryStore.incrementCounter / addCounter).
    public static final String DISCONNECT_TOTAL = "disconnect_total";
    public static final String RECONNECT_ATTEMPT_TOTAL = "reconnect_attempt_total";
    public static final String FGS_FALLBACK_NOTIF_TOTAL = "fgs_fallback_notif_total";
    public static final String FGS_START_MIC_TOTAL = "fgs_start_mic_total";
    public static final String GPS_SAMPLE_TOTAL = "gps_sample_total";
    public static final String GPS_TIMEOUT_TOTAL = "gps_timeout_total";
    public static final String LOGCAT_MONITOR_RESTART_TOTAL = "logcat_monitor_restart_total";
    public static final String PTT_DUPLICATE_DEDUPED_TOTAL = "ptt_duplicate_deduped_total";
    public static final String PTT_FLOOR_YIELD_TOTAL = "ptt_floor_yield_total";
    public static final String PTT_GRANTED_TOTAL = "ptt_granted_total";
    /** The mic could not start for a PTT press. */
    public static final String PTT_MIC_FAILED_TOTAL = "ptt_mic_failed_total";
    public static final String PTT_REJECT_TOTAL = "ptt_reject_total";
    public static final String PTT_SERVER_DOWN_TOTAL = "ptt_server_down_total";
    public static final String PTT_TOT_CUTOFF_TOTAL = "ptt_tot_cutoff_total";
    public static final String SYS_DIRTY_EXIT_TOTAL = "sys_dirty_exit_total";
    public static final String SYS_MAIN_LOOPER_STALL_TOTAL = "sys_main_looper_stall_total";

    // Latencies (TelemetryStore.recordLatencyMs).
    public static final String COLD_START_TTID_MS = "cold_start_ttid_ms";
    public static final String CHANNEL_SWITCH_MS = "channel_switch_ms";
    public static final String GPS_FIX_DURATION_MS = "gps_fix_duration_ms";
    public static final String PTT_UI_FEEDBACK_MS = "ptt_ui_feedback_ms";
    public static final String PTT_KEYDOWN_TO_TX_MS = "ptt_keydown_to_tx_ms";
    public static final String PTT_LIVENESS_PROBE_MS = "ptt_liveness_probe_ms";
}
