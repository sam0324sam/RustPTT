/*
 * Copyright (C) 2026 Sam (RustPTT)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.mumla.service;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Probes cached Linux {@code /proc/asound} playback status nodes with zero-allocation reads
 * and Move-to-Front ordering for sub-millisecond BCLO collision detection.
 */
final class AlsaPlaybackProbe {
    private static final String TAG = AlsaPlaybackProbe.class.getName();
    private static final Set<String> PREFERRED_ALSA_PCM_NODES = new HashSet<>(Arrays.asList(
            "pcm0p", "pcm1p", "pcm3p", "pcm4p", "pcm12p", "pcm14p", "pcm18p", "pcm36p"
    ));
    private static final byte[] RUNNING_ASCII = { 'R', 'U', 'N', 'N', 'I', 'N', 'G' };

    private volatile String[] mPlaybackPaths = new String[0];
    private final byte[] mReadBuf = new byte[32];

    void scanPlaybackPaths() {
        List<String> preferred = new ArrayList<>();
        List<String> allFound = new ArrayList<>();
        File asoundDir = new File("/proc/asound");
        if (asoundDir.exists() && asoundDir.isDirectory()) {
            File[] cards = asoundDir.listFiles();
            if (cards != null) {
                for (File card : cards) {
                    if (!card.isDirectory() || !card.getName().startsWith("card")) continue;
                    File[] pcms = card.listFiles();
                    if (pcms == null) continue;
                    for (File pcm : pcms) {
                        String pcmName = pcm.getName();
                        if (!pcm.isDirectory() || !pcmName.endsWith("p")) continue;
                        File[] subs = pcm.listFiles();
                        if (subs == null) continue;
                        for (File sub : subs) {
                            File status = new File(sub, "status");
                            if (status.exists() && status.canRead()) {
                                String path = status.getAbsolutePath();
                                allFound.add(path);
                                if (PREFERRED_ALSA_PCM_NODES.contains(pcmName)) {
                                    preferred.add(path);
                                }
                            }
                        }
                    }
                }
            }
        }
        List<String> selected = !preferred.isEmpty() ? preferred : allFound;
        mPlaybackPaths = selected.toArray(new String[0]);
        Log.i(TAG, "Cached " + mPlaybackPaths.length + " ALSA playback status paths (filtered from " + allFound.size() + " total).");
    }

    boolean isPlaybackRunning() {
        String[] paths = mPlaybackPaths;
        if (paths == null || paths.length == 0) {
            return false;
        }
        synchronized (mReadBuf) {
            for (int i = 0; i < paths.length; i++) {
                String path = paths[i];
                try (FileInputStream fis = new FileInputStream(path)) {
                    int n = fis.read(mReadBuf);
                    if (n >= RUNNING_ASCII.length && mReadBuf[0] != 'c' && containsRunningAscii(mReadBuf, n)) {
                        if (i > 0) {
                            paths[i] = paths[0];
                            paths[0] = path;
                        }
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return false;
    }

    private static boolean containsRunningAscii(byte[] buf, int len) {
        int limit = len - RUNNING_ASCII.length;
        for (int i = 0; i <= limit; i++) {
            if (buf[i] == 'R') {
                boolean match = true;
                for (int j = 1; j < RUNNING_ASCII.length; j++) {
                    if (buf[i + j] != RUNNING_ASCII[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) return true;
            }
        }
        return false;
    }
}
