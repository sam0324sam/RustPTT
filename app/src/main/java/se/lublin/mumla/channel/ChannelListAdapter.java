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

package se.lublin.mumla.channel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Drawable.ConstantState;
import android.os.RemoteException;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.content.res.ResourcesCompat;
import androidx.fragment.app.FragmentManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import se.lublin.humla.HumlaService;
import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.Server;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.mumla.R;
import se.lublin.mumla.app.UiBackgroundExecutor;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.drawable.CircleDrawable;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.util.DisplayClarityHelper;

/**
 * Created by andrew on 31/07/13.
 */
public class ChannelListAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> implements UserMenu.IUserLocalStateListener {
    private static final String TAG = ChannelListAdapter.class.getName();

    // Set particular bits to make the integer-based model item ids unique.
    public static final long CHANNEL_ID_MASK = (0x1L << 32);
    public static final long USER_ID_MASK = (0x1L << 33);
    private static final int AVATAR_CACHE_ENTRIES = 16;
    private static final int MAX_AVATAR_DIM_PX = 96;

    private final Context mContext;
    private IHumlaService mService;
    private final MumlaDatabase mDatabase;
    private List<Integer> mRootChannels;
    private final List<Node> mNodes;
    /**
     * A mapping of user-set channel expansions.
     * If a key is not mapped, default to hiding empty channels.
     */
    private final HashMap<Integer, Boolean> mExpandedChannels;
    private OnUserClickListener mUserClickListener;
    private OnChannelClickListener mChannelClickListener;
    private boolean mShowChannelUserCount;
    private final FragmentManager mFragmentManager;

    // Cached display clarity settings and drawables to avoid per-bind SharedPreferences / resource lookups
    private final boolean mClarityModeEnabled;
    private final Typeface mCubicTypeface;
    private final float mChannelIndentPx;
    private final Drawable mDrawableSelfDeafened;
    private final Drawable mDrawableDeafened;
    private final Drawable mDrawableSelfMuted;
    private final Drawable mDrawableMuted;
    private final Drawable mDrawableSuppressed;
    private final Drawable mDrawableTalkingOn;
    private final Drawable mDrawableTalkingOff;
    private final LruCache<Integer, CachedAvatar> mAvatarCache = new LruCache<>(AVATAR_CACHE_ENTRIES);

    private static final class CachedAvatar {
        final int textureHash;
        final Drawable drawable;

        CachedAvatar(int textureHash, Drawable drawable) {
            this.textureHash = textureHash;
            this.drawable = drawable;
        }
    }

    public ChannelListAdapter(Context context, IHumlaService service, MumlaDatabase database,
                              FragmentManager fragmentManager,
                              boolean showChannelUserCount) throws RemoteException {
        setHasStableIds(true);
        mContext = context;
        mService = service;
        mDatabase = database;
        mFragmentManager = fragmentManager;
        mShowChannelUserCount = showChannelUserCount;

        mClarityModeEnabled = DisplayClarityHelper.isClarityModeEnabled(context);
        Typeface cubic = null;
        if (mClarityModeEnabled) {
            try {
                cubic = ResourcesCompat.getFont(context, R.font.cubic_11);
            } catch (Exception e) {
                Log.w(TAG, "Failed to load cached Cubic-11 font", e);
            }
        }
        mCubicTypeface = cubic;
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        mChannelIndentPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, DisplayClarityHelper.getChannelIndentDp(context), metrics);

        mDrawableSelfDeafened = ContextCompat.getDrawable(context, R.drawable.outline_circle_deafened);
        mDrawableDeafened = ContextCompat.getDrawable(context, R.drawable.outline_circle_server_deafened);
        mDrawableSelfMuted = ContextCompat.getDrawable(context, R.drawable.outline_circle_muted);
        mDrawableMuted = ContextCompat.getDrawable(context, R.drawable.outline_circle_server_muted);
        mDrawableSuppressed = ContextCompat.getDrawable(context, R.drawable.outline_circle_suppressed);
        mDrawableTalkingOn = ContextCompat.getDrawable(context, R.drawable.outline_circle_talking_on);
        mDrawableTalkingOff = ContextCompat.getDrawable(context, R.drawable.outline_circle_talking_off);

        mRootChannels = new ArrayList<>();
        mRootChannels.add(0);

        // Use ArrayList for O(1) random access in onBindViewHolder / getItemId / getItemViewType
        mNodes = new ArrayList<>();
        mExpandedChannels = new HashMap<>();
        updateChannels();
    }

    private void applyCachedTypefaceStyle(TextView textView, int style) {
        if (mClarityModeEnabled) {
            if (mCubicTypeface != null) {
                textView.setTypeface(mCubicTypeface, style);
            } else {
                textView.setTypeface(textView.getTypeface(), style);
            }
            boolean wantBold = (style & Typeface.BOLD) != 0;
            textView.setPaintFlags(wantBold
                    ? (textView.getPaintFlags() | Paint.FAKE_BOLD_TEXT_FLAG)
                    : (textView.getPaintFlags() & ~Paint.FAKE_BOLD_TEXT_FLAG));
            return;
        }
        textView.setTypeface(null, style);
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup viewGroup, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(mContext);
        View view = inflater.inflate(viewType, viewGroup, false);
        if (viewType == R.layout.channel_row) {
            return new ChannelViewHolder(view);
        } else if (viewType == R.layout.channel_user_row) {
            return new UserViewHolder(view);
        }
        throw new IllegalArgumentException("Unknown viewType: " + viewType);
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
        final Node node = mNodes.get(position);
        if (node.isChannel()) {
            final IChannel channel = node.getChannel();
            final ChannelViewHolder cvh = (ChannelViewHolder) viewHolder;
            cvh.itemView.setOnClickListener(v -> {
                if (mChannelClickListener != null) {
                    mChannelClickListener.onChannelClick(channel);
                }
            });

            final boolean expandUsable = !channel.getSubchannels().isEmpty() ||
                    channel.getSubchannelUserCount() > 0;
            cvh.mChannelExpandToggle.setImageResource(node.isExpanded() ?
                    R.drawable.ic_action_expanded : R.drawable.ic_action_collapsed);
            cvh.mChannelExpandToggle.setOnClickListener(v -> {
                mExpandedChannels.put(channel.getId(), !node.isExpanded());
                updateChannels();
                notifyDataSetChanged();
            });
            cvh.mChannelExpandToggle.setEnabled(expandUsable);
            cvh.mChannelExpandToggle.setVisibility(expandUsable ? View.VISIBLE : View.INVISIBLE);

            cvh.mChannelName.setText(channel.getName());

            int nameTypeface = Typeface.NORMAL;
            if (mService != null && mService.isConnected()) {
                IChannel ourChan = null;
                try {
                    ourChan = mService.HumlaSession().getSessionChannel();
                } catch (HumlaDisconnectedException | IllegalStateException e) {
                    Log.d(TAG, "exception in onBindViewHolder: " + e);
                }
                if (ourChan != null) {
                    if (channel.equals(ourChan)) {
                        nameTypeface |= Typeface.BOLD;
                        if (!channel.getLinks().isEmpty()) {
                            nameTypeface |= Typeface.ITALIC;
                        }
                    }
                    if (channel.getLinks().contains(ourChan)) {
                        nameTypeface |= Typeface.ITALIC;
                    }
                }
            }
            applyCachedTypefaceStyle(cvh.mChannelName, nameTypeface);

            if (mShowChannelUserCount) {
                cvh.mChannelUserCount.setVisibility(View.VISIBLE);
                int userCount = channel.getSubchannelUserCount();
                cvh.mChannelUserCount.setText(String.valueOf(userCount));
            } else {
                cvh.mChannelUserCount.setVisibility(View.GONE);
            }

            float margin = node.getDepth() * mChannelIndentPx;
            cvh.mChannelHolder.setPadding((int) margin,
                    cvh.mChannelHolder.getPaddingTop(),
                    cvh.mChannelHolder.getPaddingRight(),
                    cvh.mChannelHolder.getPaddingBottom());

            cvh.mJoinButton.setOnClickListener(v -> {
                if (mService != null && mService.isConnected()) {
                    try {
                        ChannelListFragment.markChannelJoinRequested(channel.getId());
                        mService.HumlaSession().joinChannel(channel.getId());
                    } catch (HumlaDisconnectedException | IllegalStateException e) {
                        Log.d(TAG, "joinChannel ignored while disconnected: " + e);
                    }
                }
            });

            cvh.mMoreButton.setOnClickListener(v -> {
                ChannelMenu menu = new ChannelMenu(mContext, channel, mService, mDatabase, mFragmentManager);
                menu.showPopup(v);
            });

            cvh.itemView.setOnLongClickListener(v -> {
                cvh.mMoreButton.performClick();
                return true;
            });
        } else if (node.isUser()) {
            final IUser user = node.getUser();
            final UserViewHolder uvh = (UserViewHolder) viewHolder;
            uvh.itemView.setOnClickListener(v -> {
                if (mUserClickListener != null) {
                    mUserClickListener.onUserClick(user);
                }
            });

            uvh.mUserName.setText(user.getName());

            int selfSession = -1;
            try {
                if (mService != null && mService.isConnected()) {
                    selfSession = mService.HumlaSession().getSessionId();
                }
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "exception in onBindViewHolder: " + e);
            }

            int typefaceStyle = (mService != null && mService.isConnected() && user.getSession() == selfSession)
                    ? Typeface.BOLD : Typeface.NORMAL;
            applyCachedTypefaceStyle(uvh.mUserName, typefaceStyle);

            uvh.mUserTalkHighlight.setImageDrawable(getTalkStateDrawable(user));

            float margin = (node.getDepth() + 1) * mChannelIndentPx;
            uvh.mUserHolder.setPadding((int) margin,
                    uvh.mUserHolder.getPaddingTop(),
                    uvh.mUserHolder.getPaddingRight(),
                    uvh.mUserHolder.getPaddingBottom());

            uvh.mMoreButton.setOnClickListener(v -> {
                if (mService instanceof MumlaService) {
                    UserMenu menu = new UserMenu(mContext, user, (MumlaService) mService,
                            mFragmentManager, ChannelListAdapter.this);
                    menu.showPopup(v);
                }
            });

            uvh.itemView.setOnLongClickListener(v -> {
                uvh.mMoreButton.performClick();
                return true;
            });
        }
    }

    @Override
    public int getItemCount() {
        return mNodes.size();
    }

    @Override
    public int getItemViewType(int position) {
        Node node = mNodes.get(position);
        if (node.isChannel()) {
            return R.layout.channel_row;
        } else if (node.isUser()) {
            return R.layout.channel_user_row;
        } else {
            return 0;
        }
    }

    @Override
    public long getItemId(int position) {
        try {
            Long id = mNodes.get(position).getId();
            return id != null ? id : -1L;
        } catch (RemoteException e) {
            Log.w(TAG, "getItemId failed", e);
        }
        return -1L;
    }

    /**
     * Updates the channel tree model.
     * To be used after any channel tree modifications.
     */
    public void updateChannels() {
        if (mService == null || !mService.isConnected()) {
            return;
        }

        mNodes.clear();
        try {
            IHumlaSession session = mService.HumlaSession();
            for (int cid : mRootChannels) {
                IChannel channel = session.getChannel(cid);
                if (channel != null) {
                    constructNodes(null, channel, 0, mNodes);
                }
            }
        } catch (HumlaDisconnectedException | IllegalStateException e) {
            Log.d(TAG, "exception in updateChannels: " + e);
        }
    }

    /**
     * Update a user's state icon
     * @param user The user to update.
     * @param view The view containing this adapter.
     */
    public void updateUserStates(IUser user, RecyclerView view) {
        if (user == null || view == null) {
            return;
        }
        long itemId = user.getSession() | USER_ID_MASK;
        RecyclerView.ViewHolder holder = view.findViewHolderForItemId(itemId);
        if (holder instanceof UserViewHolder) {
            UserViewHolder uvh = (UserViewHolder) holder;
            Drawable newState = getTalkStateDrawable(user);
            Drawable current = uvh.mUserTalkHighlight.getDrawable();
            if (current == null) {
                uvh.mUserTalkHighlight.setImageDrawable(newState);
                return;
            }
            ConstantState curState = current.getCurrent().getConstantState();
            ConstantState newConstState = newState != null ? newState.getConstantState() : null;
            if (curState == null || !curState.equals(newConstState)) {
                uvh.mUserTalkHighlight.setImageDrawable(newState);
            }
        }
    }

    private Drawable getTalkStateDrawable(IUser user) {
        if (user.isSelfDeafened()) {
            return mDrawableSelfDeafened;
        } else if (user.isDeafened()) {
            return mDrawableDeafened;
        } else if (user.isSelfMuted()) {
            return mDrawableSelfMuted;
        } else if (user.isMuted()) {
            return mDrawableMuted;
        } else if (user.isSuppressed()) {
            return mDrawableSuppressed;
        } else if (user.getTalkState() == TalkState.TALKING
                || user.getTalkState() == TalkState.SHOUTING
                || user.getTalkState() == TalkState.WHISPERING) {
            return mDrawableTalkingOn;
        } else {
            byte[] texture = user.getTexture();
            if (texture != null && texture.length > 0) {
                Drawable avatar = getOrDecodeAvatar(user.getSession(), texture);
                if (avatar != null) {
                    return avatar;
                }
            }
        }
        return mDrawableTalkingOff;
    }

    private Drawable getOrDecodeAvatar(int sessionId, byte[] texture) {
        int hash = Arrays.hashCode(texture);
        CachedAvatar cached = mAvatarCache.get(sessionId);
        if (cached != null && cached.textureHash == hash) {
            return cached.drawable;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(texture, 0, texture.length, bounds);

            int sampleSize = 1;
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDim / sampleSize > MAX_AVATAR_DIM_PX * 2) {
                sampleSize *= 2;
            }

            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sampleSize;
            Bitmap bitmap = BitmapFactory.decodeByteArray(texture, 0, texture.length, decodeOpts);
            if (bitmap != null) {
                Drawable drawable = new CircleDrawable(mContext.getResources(), bitmap);
                mAvatarCache.put(sessionId, new CachedAvatar(hash, drawable));
                return drawable;
            }
        } catch (OutOfMemoryError | Exception e) {
            Log.w(TAG, "Avatar decode failed for session " + sessionId, e);
        }
        return null;
    }

    public int getUserPosition(int session) {
        long itemId = session | USER_ID_MASK;
        for (int i = 0; i < mNodes.size(); i++) {
            Node node = mNodes.get(i);
            try {
                Long id = node.getId();
                if (id != null && id == itemId) {
                    return i;
                }
            } catch (RemoteException e) {
                Log.w(TAG, "getUserPosition failed", e);
            }
        }
        return -1;
    }

    public int getChannelPosition(int channelId) {
        long itemId = channelId | CHANNEL_ID_MASK;
        for (int i = 0; i < mNodes.size(); i++) {
            Node node = mNodes.get(i);
            try {
                Long id = node.getId();
                if (id != null && id == itemId) {
                    return i;
                }
            } catch (RemoteException e) {
                Log.w(TAG, "getChannelPosition failed", e);
            }
        }
        return -1;
    }

    public void setOnUserClickListener(OnUserClickListener listener) {
        mUserClickListener = listener;
    }

    public void setOnChannelClickListener(OnChannelClickListener listener) {
        mChannelClickListener = listener;
    }

    /**
     * Sets whether to show the channel user count in a channel row.
     */
    public void setShowChannelUserCount(boolean showUserCount) {
        mShowChannelUserCount = showUserCount;
        notifyDataSetChanged();
    }

    private void constructNodes(Node parent, IChannel channel, int depth,
                                List<Node> nodes) {
        Node channelNode = new Node(parent, depth, channel);
        nodes.add(channelNode);

        Boolean expandSetting = mExpandedChannels.get(channel.getId());
        if ((expandSetting == null && channel.getSubchannelUserCount() == 0)
                || (expandSetting != null && !expandSetting)) {
            channelNode.setExpanded(false);
            return; // Skip adding children of contracted/empty channels.
        }

        for (IUser user : channel.getUsers()) {
            if (user == null) {
                continue;
            }
            nodes.add(new Node(channelNode, depth, user));
        }
        for (IChannel subc : channel.getSubchannels()) {
            constructNodes(channelNode, subc, depth + 1, nodes);
        }
    }

    public void setService(IHumlaService service) {
        mService = service;
        if (service != null && service.getConnectionState() == HumlaService.ConnectionState.CONNECTED) {
            updateChannels();
            notifyDataSetChanged();
        }
    }

    @Override
    public void onLocalUserStateUpdated(final IUser user) {
        notifyDataSetChanged();

        if (mService == null || user == null) {
            return;
        }
        final Server server = mService.getTargetServer();
        if (server != null && user.getUserId() >= 0 && server.isSaved()) {
            final long serverId = server.getId();
            final int userId = user.getUserId();
            final boolean localMuted = user.isLocalMuted();
            final boolean localIgnored = user.isLocalIgnored();
            UiBackgroundExecutor.execute(() -> {
                try {
                    if (localMuted) {
                        mDatabase.addLocalMutedUser(serverId, userId);
                    } else {
                        mDatabase.removeLocalMutedUser(serverId, userId);
                    }
                    if (localIgnored) {
                        mDatabase.addLocalIgnoredUser(serverId, userId);
                    } else {
                        mDatabase.removeLocalIgnoredUser(serverId, userId);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to persist local mute/ignore state", e);
                }
            });
        }
    }

    private static class UserViewHolder extends RecyclerView.ViewHolder {
        public final LinearLayout mUserHolder;
        public final TextView mUserName;
        public final ImageView mUserTalkHighlight;
        public final ImageView mMoreButton;

        public UserViewHolder(View itemView) {
            super(itemView);
            mUserHolder = itemView.findViewById(R.id.user_row_title);
            mUserTalkHighlight = itemView.findViewById(R.id.user_row_talk_highlight);
            mUserName = itemView.findViewById(R.id.user_row_name);
            mMoreButton = itemView.findViewById(R.id.user_row_more);
        }
    }

    private static class ChannelViewHolder extends RecyclerView.ViewHolder {
        public final LinearLayout mChannelHolder;
        public final ImageView mChannelExpandToggle;
        public final TextView mChannelName;
        public final TextView mChannelUserCount;
        public final ImageView mJoinButton;
        public final ImageView mMoreButton;

        public ChannelViewHolder(View itemView) {
            super(itemView);
            mChannelHolder = itemView.findViewById(R.id.channel_row_title);
            mChannelExpandToggle = itemView.findViewById(R.id.channel_row_expand);
            mChannelName = itemView.findViewById(R.id.channel_row_name);
            mChannelUserCount = itemView.findViewById(R.id.channel_row_count);
            mJoinButton = itemView.findViewById(R.id.channel_row_join);
            mMoreButton = itemView.findViewById(R.id.channel_row_more);
        }
    }

    private static class Node {
        private final Node mParent;
        private IChannel mChannel;
        private IUser mUser;
        private final int mDepth;
        private boolean mExpanded;

        public Node(Node parent, int depth, IChannel channel) {
            mParent = parent;
            mChannel = channel;
            mDepth = depth;
            mExpanded = true;
        }

        public Node(Node parent, int depth, IUser user) {
            mParent = parent;
            mUser = user;
            mDepth = depth;
        }

        public boolean isChannel() {
            return mChannel != null;
        }

        public boolean isUser() {
            return mUser != null;
        }

        public Node getParent() {
            return mParent;
        }

        public IChannel getChannel() {
            return mChannel;
        }

        public IUser getUser() {
            return mUser;
        }

        public Long getId() throws RemoteException {
            if (isChannel()) {
                return CHANNEL_ID_MASK | mChannel.getId();
            } else if (isUser()) {
                return USER_ID_MASK | mUser.getSession();
            }
            return null;
        }

        public int getDepth() {
            return mDepth;
        }

        public boolean isExpanded() {
            return mExpanded;
        }

        public void setExpanded(boolean expanded) {
            mExpanded = expanded;
        }
    }
}
