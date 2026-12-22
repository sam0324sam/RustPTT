package se.lublin.mumla.service;

/**
 * Whether the server of the current connection does floor control: it does once it has sent
 * any RustpttFloor on this connection (it sends a snapshot right after ServerSync). Until then,
 * and on an old server, the client keeps its local floor logic (legacy mode). Pure; written on
 * the main thread, read on the PTT thread.
 */
final class FloorCapability {
    private volatile boolean mFloorSeen;

    /** A new connection starts (or the old one ended): legacy until the server shows otherwise. */
    void onConnectionReset() {
        mFloorSeen = false;
    }

    /** Any RustpttFloor arrived on this connection. */
    void onFloorMessage() {
        mFloorSeen = true;
    }

    /** Floor mode: the server judges every press; the local pre-check and yield are off. */
    boolean isFloorMode() {
        return mFloorSeen;
    }
}
