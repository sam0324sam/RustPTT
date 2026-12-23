package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** "Got it, keep reconnecting" must close the windows for the whole outage, not for one attempt. */
public class OutageNoticeTest {
    private final OutageNotice notice = new OutageNotice();

    @Test
    public void acknowledgedOutageStaysQuietThroughFailedRetries() {
        assertFalse(notice.isErrorShown(true));
        notice.acknowledge();
        for (int i = 0; i < 3; i++) {
            notice.onAttempt(true);
            assertTrue(notice.isAcknowledged());
            assertTrue(notice.isErrorShown(true));
        }
    }

    @Test
    public void theNextOutageShowsAgain() {
        notice.acknowledge();
        notice.onAttempt(true);
        notice.onConnected();
        assertFalse(notice.isAcknowledged());
        assertFalse(notice.isErrorShown(true));
    }

    /** A kick or a refused password during the outage needs the user: it must show. */
    @Test
    public void anErrorThatEndsTheReconnectShows() {
        notice.acknowledge();
        notice.onAttempt(true);
        notice.onStopped();
        assertFalse(notice.isErrorShown(false));
    }

    @Test
    public void connectingToAServerByHandStartsAfresh() {
        notice.acknowledge();
        notice.onAttempt(false);
        assertFalse(notice.isAcknowledged());
        assertFalse(notice.isErrorShown(true));
    }

    @Test
    public void aDismissedErrorStaysDismissedUntilTheNextAttempt() {
        notice.markErrorShown();
        assertTrue(notice.isErrorShown(false));
        notice.onAttempt(false);
        assertFalse(notice.isErrorShown(false));
    }
}
