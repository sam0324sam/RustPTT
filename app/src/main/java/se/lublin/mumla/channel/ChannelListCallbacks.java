package se.lublin.mumla.channel;

import android.view.View;

import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;

/** What a channel list row asks of its host; {@link ChannelListAdapter} itself only renders. */
public interface ChannelListCallbacks {
    /** The join button of a channel row. */
    void onJoin(IChannel channel);

    /** The more button (or a long press) of a channel row. */
    void onChannelMore(View anchor, IChannel channel);

    /** The more button (or a long press) of a user row. */
    void onUserMore(View anchor, IUser user);

    /** A user's local mute or ignore changed: redraw and remember it. */
    void onLocalStateChanged(IUser user);
}
