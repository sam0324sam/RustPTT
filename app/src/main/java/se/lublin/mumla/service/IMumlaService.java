package se.lublin.mumla.service;

import java.util.List;

import se.lublin.humla.IHumlaService;

/**
 * Created by andrew on 28/02/17.
 */
public interface IMumlaService extends IHumlaService {
    void clearChatNotifications();

    void markErrorShown();

    boolean isErrorShown();

    void onTalkKeyDown();

    void onTalkKeyUp();

    List<IChatMessage> getMessageLog();

    void clearMessageLog();

    void setSuppressNotifications(boolean suppressNotifications);

    /** A key press or touch in the app: restarts the idle pocket-lock count (radio only). */
    void notifyUserActivity();

    /** Session calls for the UI that are safe while disconnected. */
    SessionGateway getSessionGateway();

    /** The start-up auto-connect; the UI only asks it (see {@link StartupAutoConnector}). */
    StartupAutoConnector getStartupAutoConnector();
}
