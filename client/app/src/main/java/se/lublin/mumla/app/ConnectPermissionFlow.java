package se.lublin.mumla.app;

import android.os.Build;

import androidx.annotation.NonNull;

/**
 * The runtime permissions a connect asks for, in order. Pure: from what is granted and what was
 * already asked to the next request, or {@link Step#READY}. The activity requests the step's
 * permissions and calls {@link #next} again when the answer comes back.
 */
public final class ConnectPermissionFlow {
    private ConnectPermissionFlow() {
    }

    public enum Step {
        /** The microphone; asked every time it is missing (no connect without it). */
        RECORD_AUDIO,
        /** Notifications (Android 13+), asked once per activity. */
        POST_NOTIFICATIONS,
        /** Foreground location, asked once per activity. */
        LOCATION,
        /**
         * Background location ("Allow all the time", Android 10+), asked once ever and only after
         * foreground location is granted (Android 11+ refuses both in one request).
         */
        BACKGROUND_LOCATION,
        /** Everything asked: connect. */
        READY
    }

    /** What is granted and what was asked so far. */
    public static final class State {
        final int sdkInt;
        final boolean micGranted;
        final boolean notificationsGranted;
        final boolean notificationsAsked;
        final boolean locationGranted;
        final boolean locationAsked;
        final boolean backgroundLocationGranted;
        final boolean backgroundLocationAsked;

        public State(int sdkInt, boolean micGranted, boolean notificationsGranted,
                     boolean notificationsAsked, boolean locationGranted, boolean locationAsked,
                     boolean backgroundLocationGranted, boolean backgroundLocationAsked) {
            this.sdkInt = sdkInt;
            this.micGranted = micGranted;
            this.notificationsGranted = notificationsGranted;
            this.notificationsAsked = notificationsAsked;
            this.locationGranted = locationGranted;
            this.locationAsked = locationAsked;
            this.backgroundLocationGranted = backgroundLocationGranted;
            this.backgroundLocationAsked = backgroundLocationAsked;
        }
    }

    @NonNull
    public static Step next(@NonNull State s) {
        if (!s.micGranted) {
            return Step.RECORD_AUDIO;
        }
        if (s.sdkInt >= Build.VERSION_CODES.TIRAMISU && !s.notificationsAsked && !s.notificationsGranted) {
            return Step.POST_NOTIFICATIONS;
        }
        if (!s.locationAsked && !s.locationGranted) {
            return Step.LOCATION;
        }
        if (s.sdkInt >= Build.VERSION_CODES.Q && !s.backgroundLocationAsked && s.locationGranted
                && !s.backgroundLocationGranted) {
            return Step.BACKGROUND_LOCATION;
        }
        return Step.READY;
    }
}
