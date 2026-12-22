package se.lublin.mumla.service;

import se.lublin.mumla.logging.LogUploadClient;

/** The few service calls the settings screen needs, handed out by {@link MumlaService.MumlaBinder}. */
public interface RemoteOps {
    boolean isConnected();

    boolean isInChannel();

    /** Uploads the diagnostic log over the connection; {@code cb} gets null or an error text. */
    void uploadDebugLog(String reason, LogUploadClient.Callback cb);
}
