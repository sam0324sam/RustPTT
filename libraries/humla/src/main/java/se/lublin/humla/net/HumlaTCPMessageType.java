/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.humla.net;

import java.util.HashMap;
import java.util.Map;

/**
 * Message types pulled from the Mumble project's 'Message.h' for protocol version 1.2.4,
 * plus the RustPTT extension types (100 and up). The wire id is explicit: it is not the ordinal.
 */
public enum HumlaTCPMessageType {
    Version(0),
    UDPTunnel(1),
    Authenticate(2),
    Ping(3),
    Reject(4),
    ServerSync(5),
    ChannelRemove(6),
    ChannelState(7),
    UserRemove(8),
    UserState(9),
    BanList(10),
    TextMessage(11),
    PermissionDenied(12),
    ACL(13),
    QueryUsers(14),
    CryptSetup(15),
    ContextActionModify(16),
    ContextAction(17),
    UserList(18),
    VoiceTarget(19),
    PermissionQuery(20),
    CodecVersion(21),
    UserStats(22),
    RequestBlob(23),
    ServerConfig(24),
    SuggestConfig(25),
    // RustPTT extensions.
    RustpttLocation(100),
    RustpttOta(101),
    RustpttLog(102),
    RustpttFloor(103);

    private static final Map<Integer, HumlaTCPMessageType> BY_WIRE_ID = new HashMap<>();
    static {
        for (HumlaTCPMessageType t : values()) {
            BY_WIRE_ID.put(t.mWireId, t);
        }
    }

    private final int mWireId;

    HumlaTCPMessageType(int wireId) {
        mWireId = wireId;
    }

    /** The id written on the wire in the TCP message header. */
    public int wireId() {
        return mWireId;
    }

    /** @return the type for a wire id, or null if it is not known. */
    public static HumlaTCPMessageType fromWireId(int id) {
        return BY_WIRE_ID.get(id);
    }
}
