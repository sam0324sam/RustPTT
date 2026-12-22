package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.HumlaTCPMessageListener;

public class TcpMessageTableTest {

    @Test
    public void everyTypeDispatchesToItsOwnCallback() throws Exception {
        for (HumlaTCPMessageType type : HumlaTCPMessageType.values()) {
            assertTrue(type.name(), TcpMessageTable.handles(type));
            if (type == HumlaTCPMessageType.ContextActionModify) {
                continue;
            }
            Recorder recorder = new Recorder();
            TcpMessageTable.dispatch(recorder.listener(), defaultInstance(type), type);
            assertEquals(type.name(), List.of("message" + type.name()), recorder.calls);
        }
    }

    @Test
    public void contextActionModifySplitsIntoAddAndRemove() {
        Recorder add = new Recorder();
        TcpMessageTable.dispatch(add.listener(), Mumble.ContextActionModify.newBuilder().setAction("a")
                .setOperation(Mumble.ContextActionModify.Operation.Add).build(),
                HumlaTCPMessageType.ContextActionModify);
        assertEquals(List.of("messageContextActionModify"), add.calls);

        Recorder remove = new Recorder();
        TcpMessageTable.dispatch(remove.listener(), Mumble.ContextActionModify.newBuilder().setAction("a")
                .setOperation(Mumble.ContextActionModify.Operation.Remove).build(),
                HumlaTCPMessageType.ContextActionModify);
        assertEquals(List.of("messageRemoveContextAction"), remove.calls);
    }

    @Test
    public void everyTypeParsesWithItsOwnMessageClass() throws Exception {
        for (HumlaTCPMessageType type : HumlaTCPMessageType.values()) {
            try {
                MessageLite parsed = TcpMessageTable.parse(new byte[0], type);
                assertEquals(type.name(), messageClass(type), parsed.getClass());
            } catch (InvalidProtocolBufferException e) {
                // Types with required fields reject empty input, but not as an unknown type.
                assertNotEquals(type.name(), "Unknown TCP data passed.", e.getMessage());
            }
        }
    }

    @Test
    public void parseRoundTripsAMessage() throws Exception {
        Mumble.Ping ping = Mumble.Ping.newBuilder().setTimestamp(42L).setGood(7).build();
        MessageLite parsed = TcpMessageTable.parse(ping.toByteArray(), HumlaTCPMessageType.Ping);
        assertEquals(ping, parsed);
    }

    @Test
    public void unknownTypeIsRejectedAsBefore() {
        try {
            TcpMessageTable.parse(new byte[0], null);
            fail();
        } catch (InvalidProtocolBufferException e) {
            assertEquals("Unknown TCP data passed.", e.getMessage());
        }
    }

    private static Class<?> messageClass(HumlaTCPMessageType type) throws ClassNotFoundException {
        return Class.forName(Mumble.class.getName() + "$" + type.name());
    }

    private static MessageLite defaultInstance(HumlaTCPMessageType type) throws Exception {
        return (MessageLite) messageClass(type).getMethod("getDefaultInstance").invoke(null);
    }

    /** Records which listener callback ran. */
    private static final class Recorder implements InvocationHandler {
        final List<String> calls = new ArrayList<>();

        HumlaTCPMessageListener listener() {
            return (HumlaTCPMessageListener) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{HumlaTCPMessageListener.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            calls.add(method.getName());
            return null;
        }
    }
}
