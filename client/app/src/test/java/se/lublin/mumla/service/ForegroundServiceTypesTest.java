package se.lublin.mumla.service;

import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ForegroundServiceTypesTest {

    @Test
    public void locationTypeOnlyWhenLocationIsGranted() {
        assertArrayEquals(new int[]{FOREGROUND_SERVICE_TYPE_MICROPHONE, FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK},
                MumlaConnectionNotification.foregroundServiceTypeCandidates(true, false));
        assertArrayEquals(new int[]{FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK},
                MumlaConnectionNotification.foregroundServiceTypeCandidates(false, false));
    }

    @Test
    public void micAndLocationFallBackOneTypeAtATime() {
        assertArrayEquals(new int[]{
                        FOREGROUND_SERVICE_TYPE_MICROPHONE | FOREGROUND_SERVICE_TYPE_LOCATION,
                        FOREGROUND_SERVICE_TYPE_MICROPHONE,
                        FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | FOREGROUND_SERVICE_TYPE_LOCATION,
                        FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK},
                MumlaConnectionNotification.foregroundServiceTypeCandidates(true, true));
    }

    @Test
    public void mediaPlaybackWithLocationWithoutMicrophone() {
        assertArrayEquals(new int[]{
                        FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | FOREGROUND_SERVICE_TYPE_LOCATION,
                        FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK},
                MumlaConnectionNotification.foregroundServiceTypeCandidates(false, true));
    }

    /** The radio's Android 8.1 firmware drops every NotificationManager.notify() of an app. */
    @Test
    public void updatesGoThroughStartForegroundWhereNoTypeIsNeeded() {
        assertTrue(MumlaConnectionNotification.updatesThroughStartForeground(27));
        assertTrue(MumlaConnectionNotification.updatesThroughStartForeground(33));
        assertFalse(MumlaConnectionNotification.updatesThroughStartForeground(34));
    }
}
