/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.mumla.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;

/**
 * Shared helpers for {@link HttpURLConnection} requests to mumla-hub and external endpoints.
 *
 * <p>On Android, {@link HttpURLConnection} is backed by the platform's internal OkHttp
 * implementation. Calling {@link HttpURLConnection#getResponseCode()} opens a response stream
 * whose underlying {@code StreamAllocation} is only released back to the connection pool when
 * the response body stream ({@code getInputStream()} or {@code getErrorStream()}) is drained
 * and closed. Relying solely on {@link HttpURLConnection#disconnect()} leaks connections and
 * defeats HTTP keep-alive reuse.</p>
 */
public final class HttpConnectionUtils {

    /**
     * Upper bound when draining ignored response bodies so a misbehaving server cannot stall
     * or exhaust memory on low-end PoC hardware.
     */
    static final int MAX_DRAIN_BYTES = 8 * 1024;
    private static final int DRAIN_BUFFER_BYTES = 1024;
    private static final String HEADER_MUMLA_TOKEN = "X-Mumla-Token";

    private HttpConnectionUtils() {}

    /**
     * Joins a Hub base URL and an endpoint path, normalizing trailing/leading slashes.
     */
    @NonNull
    public static String buildHubEndpoint(@NonNull String hubBaseUrl, @NonNull String path) {
        String base = trimTrailingSlashes(hubBaseUrl);
        String trimmedPath = path.trim();
        if (trimmedPath.isEmpty()) {
            return base;
        }
        if (trimmedPath.startsWith("/")) {
            return base + trimmedPath;
        }
        return base + "/" + trimmedPath;
    }

    /**
     * Trims surrounding whitespace and any trailing forward slashes from a URL string.
     */
    @NonNull
    public static String trimTrailingSlashes(@NonNull String url) {
        String trimmed = url.trim();
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    /**
     * Attaches the {@code X-Mumla-Token} header when a non-blank token is provided.
     */
    public static void applyHubToken(@NonNull HttpURLConnection conn, @Nullable String hubToken) {
        if (hubToken == null) {
            return;
        }
        String trimmed = hubToken.trim();
        if (!trimmed.isEmpty()) {
            conn.setRequestProperty(HEADER_MUMLA_TOKEN, trimmed);
        }
    }

    /**
     * Drains (up to {@link #MAX_DRAIN_BYTES}) and closes the HTTP response body stream for a
     * connection whose response code has already been obtained.
     *
     * <p>Call this after {@link HttpURLConnection#getResponseCode()} whenever the caller does
     * not otherwise read and close the response body (for example, fire-and-forget POST uploads
     * or non-2xx error branches). Do not call before {@code getResponseCode()} succeeds, so a
     * failed connect attempt never triggers a second connection inside a {@code finally} block.</p>
     */
    public static void drainResponseQuietly(@Nullable HttpURLConnection conn, int statusCode) {
        if (conn == null) {
            return;
        }
        InputStream stream = resolveResponseStream(conn, statusCode);
        if (stream == null) {
            return;
        }
        try (InputStream body = stream) {
            byte[] buf = new byte[DRAIN_BUFFER_BYTES];
            int remaining = MAX_DRAIN_BYTES;
            while (remaining > 0) {
                int toRead = Math.min(buf.length, remaining);
                int read = body.read(buf, 0, toRead);
                if (read == -1) {
                    break;
                }
                remaining -= read;
            }
        } catch (IOException ignored) {
            // Best-effort drain/close; caller handles statusCode or falls back to disconnectQuietly.
        }
    }

    /**
     * Safely disconnects an {@link HttpURLConnection} without throwing.
     */
    public static void disconnectQuietly(@Nullable HttpURLConnection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.disconnect();
        } catch (Exception ignored) {
            // Ignore platform disconnect quirks on already-aborted sockets.
        }
    }

    @Nullable
    private static InputStream resolveResponseStream(@NonNull HttpURLConnection conn, int statusCode) {
        if (statusCode >= HttpURLConnection.HTTP_BAD_REQUEST) {
            return conn.getErrorStream();
        }
        try {
            return conn.getInputStream();
        } catch (IOException e) {
            return conn.getErrorStream();
        }
    }
}
