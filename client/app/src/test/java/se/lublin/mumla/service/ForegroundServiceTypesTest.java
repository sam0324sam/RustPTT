package se.lublin.mumla.service;

import org.junit.Test;

import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
import static org.junit.Assert.assertArrayEquals;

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
}
