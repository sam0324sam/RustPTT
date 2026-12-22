package se.lublin.humla.net;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;

import java.util.EnumMap;
import java.util.Map;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.HumlaTCPMessageListener;

/**
 * TCP message type -> (protobuf parser, listener callback). Adding a message type is one
 * {@link #register} line here plus its enum constant and listener method.
 */
final class TcpMessageTable {
    interface Parser {
        MessageLite parse(byte[] data) throws InvalidProtocolBufferException;
    }

    interface Dispatch<M extends MessageLite> {
        void deliver(HumlaTCPMessageListener handler, M msg);
    }

    private static final class Entry<M extends MessageLite> {
        final Parser parser;
        final Dispatch<M> dispatch;

        Entry(Parser parser, Dispatch<M> dispatch) {
            this.parser = parser;
            this.dispatch = dispatch;
        }

        @SuppressWarnings("unchecked")
        void deliver(HumlaTCPMessageListener handler, MessageLite msg) {
            dispatch.deliver(handler, (M) msg);
        }
    }

    private static final Map<HumlaTCPMessageType, Entry<?>> TABLE =
            new EnumMap<>(HumlaTCPMessageType.class);

    private static <M extends MessageLite> void register(HumlaTCPMessageType type, Parser parser,
                                                         Dispatch<M> dispatch) {
        TABLE.put(type, new Entry<>(parser, dispatch));
    }

    static {
        register(HumlaTCPMessageType.Authenticate, Mumble.Authenticate::parseFrom,
                (Dispatch<Mumble.Authenticate>) HumlaTCPMessageListener::messageAuthenticate);
        register(HumlaTCPMessageType.BanList, Mumble.BanList::parseFrom,
                (Dispatch<Mumble.BanList>) HumlaTCPMessageListener::messageBanList);
        register(HumlaTCPMessageType.Reject, Mumble.Reject::parseFrom,
                (Dispatch<Mumble.Reject>) HumlaTCPMessageListener::messageReject);
        register(HumlaTCPMessageType.ServerSync, Mumble.ServerSync::parseFrom,
                (Dispatch<Mumble.ServerSync>) HumlaTCPMessageListener::messageServerSync);
        register(HumlaTCPMessageType.ServerConfig, Mumble.ServerConfig::parseFrom,
                (Dispatch<Mumble.ServerConfig>) HumlaTCPMessageListener::messageServerConfig);
        register(HumlaTCPMessageType.PermissionDenied, Mumble.PermissionDenied::parseFrom,
                (Dispatch<Mumble.PermissionDenied>) HumlaTCPMessageListener::messagePermissionDenied);
        register(HumlaTCPMessageType.UDPTunnel, Mumble.UDPTunnel::parseFrom,
                (Dispatch<Mumble.UDPTunnel>) HumlaTCPMessageListener::messageUDPTunnel);
        register(HumlaTCPMessageType.UserState, Mumble.UserState::parseFrom,
                (Dispatch<Mumble.UserState>) HumlaTCPMessageListener::messageUserState);
        register(HumlaTCPMessageType.UserRemove, Mumble.UserRemove::parseFrom,
                (Dispatch<Mumble.UserRemove>) HumlaTCPMessageListener::messageUserRemove);
        register(HumlaTCPMessageType.ChannelState, Mumble.ChannelState::parseFrom,
                (Dispatch<Mumble.ChannelState>) HumlaTCPMessageListener::messageChannelState);
        register(HumlaTCPMessageType.ChannelRemove, Mumble.ChannelRemove::parseFrom,
                (Dispatch<Mumble.ChannelRemove>) HumlaTCPMessageListener::messageChannelRemove);
        register(HumlaTCPMessageType.TextMessage, Mumble.TextMessage::parseFrom,
                (Dispatch<Mumble.TextMessage>) HumlaTCPMessageListener::messageTextMessage);
        register(HumlaTCPMessageType.ACL, Mumble.ACL::parseFrom,
                (Dispatch<Mumble.ACL>) HumlaTCPMessageListener::messageACL);
        register(HumlaTCPMessageType.QueryUsers, Mumble.QueryUsers::parseFrom,
                (Dispatch<Mumble.QueryUsers>) HumlaTCPMessageListener::messageQueryUsers);
        register(HumlaTCPMessageType.Ping, Mumble.Ping::parseFrom,
                (Dispatch<Mumble.Ping>) HumlaTCPMessageListener::messagePing);
        register(HumlaTCPMessageType.CryptSetup, Mumble.CryptSetup::parseFrom,
                (Dispatch<Mumble.CryptSetup>) HumlaTCPMessageListener::messageCryptSetup);
        register(HumlaTCPMessageType.ContextAction, Mumble.ContextAction::parseFrom,
                (Dispatch<Mumble.ContextAction>) HumlaTCPMessageListener::messageContextAction);
        register(HumlaTCPMessageType.ContextActionModify, Mumble.ContextActionModify::parseFrom,
                (Dispatch<Mumble.ContextActionModify>) TcpMessageTable::deliverContextActionModify);
        register(HumlaTCPMessageType.Version, Mumble.Version::parseFrom,
                (Dispatch<Mumble.Version>) HumlaTCPMessageListener::messageVersion);
        register(HumlaTCPMessageType.UserList, Mumble.UserList::parseFrom,
                (Dispatch<Mumble.UserList>) HumlaTCPMessageListener::messageUserList);
        register(HumlaTCPMessageType.PermissionQuery, Mumble.PermissionQuery::parseFrom,
                (Dispatch<Mumble.PermissionQuery>) HumlaTCPMessageListener::messagePermissionQuery);
        register(HumlaTCPMessageType.CodecVersion, Mumble.CodecVersion::parseFrom,
                (Dispatch<Mumble.CodecVersion>) HumlaTCPMessageListener::messageCodecVersion);
        register(HumlaTCPMessageType.UserStats, Mumble.UserStats::parseFrom,
                (Dispatch<Mumble.UserStats>) HumlaTCPMessageListener::messageUserStats);
        register(HumlaTCPMessageType.RequestBlob, Mumble.RequestBlob::parseFrom,
                (Dispatch<Mumble.RequestBlob>) HumlaTCPMessageListener::messageRequestBlob);
        register(HumlaTCPMessageType.SuggestConfig, Mumble.SuggestConfig::parseFrom,
                (Dispatch<Mumble.SuggestConfig>) HumlaTCPMessageListener::messageSuggestConfig);
        register(HumlaTCPMessageType.VoiceTarget, Mumble.VoiceTarget::parseFrom,
                (Dispatch<Mumble.VoiceTarget>) HumlaTCPMessageListener::messageVoiceTarget);
        register(HumlaTCPMessageType.RustpttLocation, Mumble.RustpttLocation::parseFrom,
                (Dispatch<Mumble.RustpttLocation>) HumlaTCPMessageListener::messageRustpttLocation);
        register(HumlaTCPMessageType.RustpttOta, Mumble.RustpttOta::parseFrom,
                (Dispatch<Mumble.RustpttOta>) HumlaTCPMessageListener::messageRustpttOta);
        register(HumlaTCPMessageType.RustpttLog, Mumble.RustpttLog::parseFrom,
                (Dispatch<Mumble.RustpttLog>) HumlaTCPMessageListener::messageRustpttLog);
        register(HumlaTCPMessageType.RustpttFloor, Mumble.RustpttFloor::parseFrom,
                (Dispatch<Mumble.RustpttFloor>) HumlaTCPMessageListener::messageRustpttFloor);
    }

    private TcpMessageTable() {
    }

    /** ContextActionModify is two callbacks: Add and Remove (any other operation: none). */
    private static void deliverContextActionModify(HumlaTCPMessageListener handler,
                                                   Mumble.ContextActionModify actionModify) {
        if (actionModify.getOperation() == Mumble.ContextActionModify.Operation.Add) {
            handler.messageContextActionModify(actionModify);
        } else if (actionModify.getOperation() == Mumble.ContextActionModify.Operation.Remove) {
            handler.messageRemoveContextAction(actionModify);
        }
    }

    static boolean handles(HumlaTCPMessageType type) {
        return TABLE.containsKey(type);
    }

    static MessageLite parse(byte[] data, HumlaTCPMessageType type) throws InvalidProtocolBufferException {
        Entry<?> e = TABLE.get(type);
        if (e == null) {
            throw new InvalidProtocolBufferException("Unknown TCP data passed.");
        }
        return e.parser.parse(data);
    }

    static void dispatch(HumlaTCPMessageListener handler, MessageLite msg, HumlaTCPMessageType type) {
        Entry<?> e = TABLE.get(type);
        if (e != null) {
            e.deliver(handler, msg);
        }
    }
}
