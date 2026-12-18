package se.lublin.humla.net;

import java.util.List;

import se.lublin.humla.protobuf.Mumble;

/**
 * Supplies the RustPTT extension payload that rides on every TCP heartbeat. Implementations are read
 * from the ping thread, so they must hand out in-memory copies and never block on I/O.
 */
public interface RustpttPingPayloadProvider {
    /** Oldest-first copy of up to {@code max} unacknowledged fixes. */
    List<Mumble.RustpttFix> pendingFixes(int max);

    /** Latest device health snapshot, or null when none is available. */
    Mumble.RustpttHealth health();

    /** The server accepted every fix with seq &lt;= ackSeq. */
    void onFixAck(long ackSeq);
}
