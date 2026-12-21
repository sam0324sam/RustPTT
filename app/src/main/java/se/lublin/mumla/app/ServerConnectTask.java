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

package se.lublin.mumla.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.AsyncTask;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;

import se.lublin.humla.HumlaService;
import se.lublin.humla.model.Server;
import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.service.DeviceRole;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.db.AccessTokenStore;
import se.lublin.mumla.db.UserPrefsStore;

/**
 * Constructs an intent for connection to a MumlaService and executes it.
 * Holds ApplicationContext (never an Activity) and uses startForegroundService on API 26+.
 */
public class ServerConnectTask extends AsyncTask<Server, Void, Intent> {
    private static final String TAG = ServerConnectTask.class.getName();

    private final Context mAppContext;
    private final AccessTokenStore mTokens;
    private final UserPrefsStore mUserPrefs;
    private final Settings mSettings;

    public ServerConnectTask(Context context, AccessTokenStore tokens, UserPrefsStore userPrefs) {
        mAppContext = context.getApplicationContext();
        mTokens = tokens;
        mUserPrefs = userPrefs;
        mSettings = Settings.getInstance(mAppContext);
    }

    @Override
    protected Intent doInBackground(Server... params) {
        if (params == null || params.length == 0 || params[0] == null) {
            return null;
        }
        Server server = params[0];

        /* Convert input method defined in settings to an integer format used by Humla. */
        int inputMethod = mSettings.getHumlaInputMethod();

        // Loudspeaker radio: always the main mic and the music stream (no handset mode).
        int audioSource = MediaRecorder.AudioSource.MIC;
        int audioStream = AudioManager.STREAM_MUSIC;

        Intent connectIntent = new Intent(mAppContext, MumlaService.class);
        connectIntent.putExtra(HumlaService.EXTRAS_SERVER, server);
        connectIntent.putExtra(HumlaService.EXTRAS_CLIENT_NAME, mAppContext.getString(R.string.app_name) + " " + BuildConfig.VERSION_NAME);
        connectIntent.putExtra(HumlaService.EXTRAS_TRANSMIT_MODE, inputMethod);
        connectIntent.putExtra(HumlaService.EXTRAS_DETECTION_THRESHOLD, mSettings.getDetectionThreshold());
        connectIntent.putExtra(HumlaService.EXTRAS_AMPLITUDE_BOOST, mSettings.getAmplitudeBoostMultiplier());
        connectIntent.putExtra(HumlaService.EXTRAS_AUTO_RECONNECT, mSettings.isAutoReconnectEnabled());
        connectIntent.putExtra(HumlaService.EXTRAS_INPUT_RATE, mSettings.getInputSampleRate());
        connectIntent.putExtra(HumlaService.EXTRAS_INPUT_QUALITY, mSettings.getInputQuality());
        connectIntent.putExtra(HumlaService.EXTRAS_FORCE_TCP, mSettings.isTcpForced());
        connectIntent.putExtra(HumlaService.EXTRAS_CELLULAR_TCP_STANDBY, mSettings.isCellularTcpStandbyEnabled());
        connectIntent.putExtra(HumlaService.EXTRAS_USE_TOR, mSettings.isTorEnabled());
        connectIntent.putStringArrayListExtra(HumlaService.EXTRAS_ACCESS_TOKENS, (ArrayList<String>) mTokens.getAccessTokens(server.getId()));
        connectIntent.putExtra(HumlaService.EXTRAS_AUDIO_SOURCE, audioSource);
        connectIntent.putExtra(HumlaService.EXTRAS_AUDIO_STREAM, audioStream);
        connectIntent.putExtra(HumlaService.EXTRAS_FRAMES_PER_PACKET, mSettings.getFramesPerPacket());
        connectIntent.putExtra(HumlaService.EXTRAS_HALF_DUPLEX, mSettings.isHalfDuplex());
        connectIntent.putExtra(HumlaService.EXTRAS_RUSTPTT_ROLE, DeviceRole.current(mAppContext));
        connectIntent.putExtra(HumlaService.EXTRAS_ENABLE_PREPROCESSOR, mSettings.isPreprocessorEnabled());
        connectIntent.putExtra(HumlaService.EXTRAS_ECHO_CANCELLATION_METHOD, mSettings.getEchoCancellationMethod());
        if (server.isSaved()) {
            ArrayList<Integer> muteHistory = (ArrayList<Integer>) mUserPrefs.getLocalMutedUsers(server.getId());
            ArrayList<Integer> ignoreHistory = (ArrayList<Integer>) mUserPrefs.getLocalIgnoredUsers(server.getId());
            connectIntent.putExtra(HumlaService.EXTRAS_LOCAL_MUTE_HISTORY, muteHistory);
            connectIntent.putExtra(HumlaService.EXTRAS_LOCAL_IGNORE_HISTORY, ignoreHistory);
        }

        connectIntent.setAction(HumlaService.ACTION_CONNECT);
        return connectIntent;
    }

    @Override
    protected void onPostExecute(Intent intent) {
        super.onPostExecute(intent);
        if (intent == null) {
            return;
        }
        try {
            ContextCompat.startForegroundService(mAppContext, intent);
        } catch (IllegalStateException e) {
            Log.e(TAG, "Failed to start foreground MumlaService", e);
            TelemetryStore.getInstance(mAppContext).recordEvent(TelemetryCodes.UI_ACTION_FAILED, 20, 0);
        }
    }
}
