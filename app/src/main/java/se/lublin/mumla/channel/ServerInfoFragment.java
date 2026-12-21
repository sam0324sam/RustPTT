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

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import se.lublin.humla.IHumlaService;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.Server;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.mumla.R;
import se.lublin.mumla.util.HumlaServiceFragment;

/**
 * A fragment that displays known information from the remote server.
 * Uses MainLooper Handler polling instead of spawning a dedicated ScheduledExecutor thread.
 */
public class ServerInfoFragment extends HumlaServiceFragment {
    private static final String TAG = ServerInfoFragment.class.getName();
    private static final long POLL_RATE_MS = 1000L;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private boolean mPolling = false;

    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mPolling) {
                return;
            }
            try {
                if (isAdded() && isVisible()) {
                    updateData();
                }
            } catch (HumlaDisconnectedException | IllegalStateException e) {
                Log.d(TAG, "ServerInfo poll skipped: " + e.getMessage());
            }
            if (mPolling) {
                mHandler.postDelayed(this, POLL_RATE_MS);
            }
        }
    };

    private TextView mProtocolView;
    private TextView mOSVersionView;
    private TextView mTCPLatencyView;
    private TextView mUDPLatencyView;
    private TextView mHostView;
    private TextView mCodecView;
    private TextView mMaxBandwidthView;
    private TextView mCurrentBandwidthView;

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_server_info, container, false);
        mProtocolView = view.findViewById(R.id.server_info_protocol);
        mOSVersionView = view.findViewById(R.id.server_info_os_version);
        mTCPLatencyView = view.findViewById(R.id.server_info_tcp_latency);
        mUDPLatencyView = view.findViewById(R.id.server_info_udp_latency);
        mHostView = view.findViewById(R.id.server_info_host);
        mMaxBandwidthView = view.findViewById(R.id.server_info_max_bandwidth);
        mCurrentBandwidthView = view.findViewById(R.id.server_info_current_bandwidth);
        mCodecView = view.findViewById(R.id.server_info_codec);
        return view;
    }

    /**
     * Updates the info from the service.
     */
    public void updateData() {
        if (!isAdded() || getService() == null || !getService().isConnected()) {
            return;
        }

        IHumlaSession session = getService().HumlaSession();
        Server target = getService().getTargetServer();

        mProtocolView.setText(getString(R.string.server_info_protocol, session.getServerRelease()));
        mOSVersionView.setText(getString(R.string.server_info_version, session.getServerOSName(), session.getServerOSVersion()));
        mTCPLatencyView.setText(getString(R.string.server_info_latency, (float) session.getTCPLatency() * 1e-3f));
        mUDPLatencyView.setText(getString(R.string.server_info_latency, (float) session.getUDPLatency() * 1e-3f));
        if (target != null) {
            mHostView.setText(getString(R.string.server_info_host,
                    target.getSrvHost(),
                    target.getSrvPort()));
        }

        String codecName = "<null>";
        HumlaUDPMessageType codecType = session.getCodec();
        if (codecType != null) {
            switch (codecType) {
                case UDPVoiceOpus:
                    codecName = "Opus";
                    break;
                case UDPVoiceCELTBeta:
                    codecName = "CELT 0.11.0";
                    break;
                case UDPVoiceCELTAlpha:
                    codecName = "CELT 0.7.0";
                    break;
                case UDPVoiceSpeex:
                    codecName = "Speex";
                    break;
                default:
                    codecName = "???";
            }
        }

        mMaxBandwidthView.setText(getString(R.string.server_info_max_bandwidth, (float) session.getMaxBandwidth() / 1000f));
        mCurrentBandwidthView.setText(getString(R.string.server_info_current_bandwidth, (float) session.getCurrentBandwidth() / 1000f));
        mCodecView.setText(getString(R.string.server_info_codec, codecName));
    }

    private void startPolling() {
        if (!mPolling) {
            mPolling = true;
            mHandler.removeCallbacks(mPollRunnable);
            mHandler.post(mPollRunnable);
        }
    }

    private void stopPolling() {
        mPolling = false;
        mHandler.removeCallbacks(mPollRunnable);
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getService() != null) {
            startPolling();
        }
    }

    @Override
    public void onStop() {
        stopPolling();
        super.onStop();
    }

    @Override
    public void onServiceBound(IHumlaService service) {
        startPolling();
    }

    @Override
    public void onServiceUnbound() {
        stopPolling();
    }

    @Override
    public void onDestroy() {
        stopPolling();
        super.onDestroy();
    }
}
