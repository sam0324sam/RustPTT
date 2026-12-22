package se.lublin.mumla.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import se.lublin.humla.protobuf.Mumble;

public class LocationSubscriptionTest {
    private final List<Mumble.RustpttLocation> sent = new ArrayList<>();
    private boolean sendOk = true;
    private long now = 1_000_000L;
    private LocationSubscription sub;

    @Before
    public void setUp() {
        sub = new LocationSubscription(m -> {
            if (!sendOk) return false;
            sent.add(m);
            return true;
        }, () -> now);
    }

    private void assertSent(int count, Mumble.RustpttLocation.Kind lastKind) {
        assertEquals(count, sent.size());
        assertEquals(lastKind, sent.get(count - 1).getKind());
    }

    @Test
    public void subscribeWhenVisibleAndConnected() {
        sub.onConnected();
        sub.setVisible(true);
        assertSent(1, Mumble.RustpttLocation.Kind.SUBSCRIBE);
        assertEquals(0L, sent.get(0).getSinceMs());
    }

    @Test
    public void visibleBeforeConnectSubscribesOnConnect() {
        sub.setVisible(true);
        assertEquals(0, sent.size());
        sub.onConnected();
        assertSent(1, Mumble.RustpttLocation.Kind.SUBSCRIBE);
        assertEquals(0L, sent.get(0).getSinceMs());
    }

    @Test
    public void hideUnsubscribes() {
        sub.onConnected();
        sub.setVisible(true);
        sub.setVisible(false);
        assertSent(2, Mumble.RustpttLocation.Kind.UNSUBSCRIBE);
        sub.setVisible(false);
        assertEquals(2, sent.size());
    }

    @Test
    public void reconnectWhileVisibleResubscribesOnce() {
        sub.onConnected();
        sub.setVisible(true);
        sub.onDisconnected();
        assertEquals(1, sent.size());
        sub.onConnected();
        assertSent(2, Mumble.RustpttLocation.Kind.SUBSCRIBE);
    }

    @Test
    public void hiddenReconnectDoesNothing() {
        sub.onConnected();
        sub.onDisconnected();
        sub.onConnected();
        assertEquals(0, sent.size());
    }

    @Test
    public void locateNowCooldown() {
        sub.onConnected();
        assertTrue(sub.locateNow());
        assertSent(1, Mumble.RustpttLocation.Kind.LOCATE_NOW);
        now += 30_000;
        assertFalse(sub.locateNow());
        assertEquals(30_000L, sub.cooldownRemainingMs());
        assertEquals(1, sent.size());
        now += 30_000;
        assertEquals(0L, sub.cooldownRemainingMs());
        assertTrue(sub.locateNow());
        assertEquals(2, sent.size());
    }

    @Test
    public void cooldownClampedWhenClockGoesBackwards() {
        sub.onConnected();
        assertTrue(sub.locateNow());
        now -= 3_600_000;
        assertEquals(60_000L, sub.cooldownRemainingMs());
    }

    @Test
    public void locateNowWhileDisconnectedFails() {
        assertFalse(sub.locateNow());
        assertEquals(0, sent.size());
        assertEquals(0L, sub.cooldownRemainingMs());
        sub.onConnected();
        assertTrue(sub.locateNow());
    }

    @Test
    public void failedSendDoesNotStartCooldown() {
        sub.onConnected();
        sendOk = false;
        assertFalse(sub.locateNow());
        assertEquals(0L, sub.cooldownRemainingMs());
        sendOk = true;
        assertTrue(sub.locateNow());
    }

    @Test
    public void afterDisconnectNothingIsSentUntilConnectedAgain() {
        sub.onConnected();
        sub.setVisible(true);
        sub.onDisconnected();
        sub.setVisible(false);
        sub.setVisible(true);
        assertFalse(sub.locateNow());
        assertEquals(1, sent.size());
    }
}
