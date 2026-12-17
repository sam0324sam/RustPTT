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

package se.lublin.humla.util;

import android.util.Log;

import java.security.cert.X509Certificate;
import java.util.concurrent.CopyOnWriteArrayList;

import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IMessage;
import se.lublin.humla.model.IUser;

/**
 * A composite wrapper around Humla observers to easily broadcast to each observer.
 * Preserves registration order and isolates per-observer exceptions so a single faulty UI observer
 * cannot disrupt core service observers.
 */
public class HumlaCallbacks implements IHumlaObserver {
    private static final String TAG = HumlaCallbacks.class.getName();
    private final CopyOnWriteArrayList<IHumlaObserver> mCallbacks;

    public HumlaCallbacks() {
        mCallbacks = new CopyOnWriteArrayList<>();
    }

    public void registerObserver(IHumlaObserver observer) {
        if (observer != null) {
            mCallbacks.addIfAbsent(observer);
        }
    }

    public void unregisterObserver(IHumlaObserver observer) {
        if (observer != null) {
            mCallbacks.remove(observer);
        }
    }

    @Override
    public void onConnected() {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onConnected();
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onConnected", t);
            }
        }
    }

    @Override
    public void onConnecting() {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onConnecting();
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onConnecting", t);
            }
        }
    }

    @Override
    public void onDisconnected(HumlaException e) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onDisconnected(e);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onDisconnected", t);
            }
        }
    }

    @Override
    public void onTLSHandshakeFailed(X509Certificate[] chain) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onTLSHandshakeFailed(chain);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onTLSHandshakeFailed", t);
            }
        }
    }

    @Override
    public void onChannelAdded(IChannel channel) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onChannelAdded(channel);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onChannelAdded", t);
            }
        }
    }

    @Override
    public void onChannelStateUpdated(IChannel channel) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onChannelStateUpdated(channel);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onChannelStateUpdated", t);
            }
        }
    }

    @Override
    public void onChannelRemoved(IChannel channel) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onChannelRemoved(channel);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onChannelRemoved", t);
            }
        }
    }

    @Override
    public void onChannelPermissionsUpdated(IChannel channel) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onChannelPermissionsUpdated(channel);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onChannelPermissionsUpdated", t);
            }
        }
    }

    @Override
    public void onUserConnected(IUser user) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onUserConnected(user);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onUserConnected", t);
            }
        }
    }

    @Override
    public void onUserStateUpdated(IUser user) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onUserStateUpdated(user);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onUserStateUpdated", t);
            }
        }
    }

    @Override
    public void onUserTalkStateUpdated(IUser user) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onUserTalkStateUpdated(user);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onUserTalkStateUpdated", t);
            }
        }
    }

    @Override
    public void onUserJoinedChannel(IUser user, IChannel newChannel, IChannel oldChannel) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onUserJoinedChannel(user, newChannel, oldChannel);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onUserJoinedChannel", t);
            }
        }
    }

    @Override
    public void onUserRemoved(IUser user, String reason) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onUserRemoved(user, reason);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onUserRemoved", t);
            }
        }
    }

    @Override
    public void onPermissionDenied(String reason) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onPermissionDenied(reason);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onPermissionDenied", t);
            }
        }
    }

    @Override
    public void onMessageLogged(IMessage message) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onMessageLogged(message);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onMessageLogged", t);
            }
        }
    }

    @Override
    public void onVoiceTargetChanged(VoiceTargetMode mode) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onVoiceTargetChanged(mode);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onVoiceTargetChanged", t);
            }
        }
    }

    @Override
    public void onLogInfo(String message) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onLogInfo(message);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onLogInfo", t);
            }
        }
    }

    @Override
    public void onLogWarning(String message) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onLogWarning(message);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onLogWarning", t);
            }
        }
    }

    @Override
    public void onLogError(String message) {
        for (IHumlaObserver observer : mCallbacks) {
            try {
                observer.onLogError(message);
            } catch (Throwable t) {
                Log.e(TAG, "Observer failed in onLogError", t);
            }
        }
    }
}
