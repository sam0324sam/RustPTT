package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.util.HumlaDisconnectedException;

/** SessionGateway.isTalking, used by the drawer and the TALK broadcast toggle. */
public class SessionGatewayTalkingTest {

    @Test
    public void talkingWhileConnectedIsReported() {
        FakeHumla humla = new FakeHumla(true, true, false);
        assertTrue(new SessionGateway(humla.service()).isTalking());
        assertFalse(new SessionGateway(new FakeHumla(true, false, false).service()).isTalking());
    }

    @Test
    public void disconnectedIsNotTalkingAndDoesNotTouchTheSession() {
        FakeHumla humla = new FakeHumla(false, true, false);
        assertFalse(new SessionGateway(humla.service()).isTalking());
        assertEquals(0, humla.sessionCalls);
    }

    @Test
    public void disconnectInBetweenIsNotTalking() {
        assertFalse(new SessionGateway(new FakeHumla(true, true, true).service()).isTalking());
        assertFalse(new SessionGateway(null).isTalking());
    }

    /** IHumlaService and IHumlaSession are wide; only the methods isTalking needs are answered. */
    private static final class FakeHumla implements InvocationHandler {
        private final boolean mConnected;
        private final boolean mTalking;
        private final boolean mDisconnectOnSession;
        int sessionCalls;

        FakeHumla(boolean connected, boolean talking, boolean disconnectOnSession) {
            mConnected = connected;
            mTalking = talking;
            mDisconnectOnSession = disconnectOnSession;
        }

        IHumlaService service() {
            return (IHumlaService) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{IHumlaService.class, IHumlaSession.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "isConnected":
                    return mConnected;
                case "HumlaSession":
                    sessionCalls++;
                    if (mDisconnectOnSession) {
                        throw new HumlaDisconnectedException();
                    }
                    return proxy;
                case "isTalking":
                    return mTalking;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
