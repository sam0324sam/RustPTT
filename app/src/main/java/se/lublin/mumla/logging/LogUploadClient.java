package se.lublin.mumla.logging;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.protobuf.ByteString;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import se.lublin.humla.protobuf.Mumble;

/**
 * Uploads gzipped logs as {@code RustpttLog UPLOAD} messages. The server answers each one with
 * exactly one {@code ACK} (echoing the request id), so one upload is in flight at a time and the
 * rest wait in a queue. Thread-safe; callbacks run on whichever thread completes the upload.
 */
public final class LogUploadClient {
    /** Largest gzip the server accepts: 900 KiB. */
    public static final int MAX_GZ = 921_600;
    public static final String ERR_DISCONNECTED = "disconnected";
    public static final String ERR_TIMEOUT = "timeout";
    public static final String ERR_QUEUE_FULL = "queue full";
    /** How long to wait for the server's ACK before sending the same upload again. */
    public static final long ACK_TIMEOUT_MS = 60_000L;
    /** Sends per upload (the first plus resends) before giving up with {@link #ERR_TIMEOUT}. */
    public static final int MAX_ATTEMPTS = 3;
    /** Waiting uploads kept, not counting the one in flight. */
    public static final int MAX_QUEUED = 16;

    /** Client-made ids are unique per upload so a resend's duplicate ACK can never match another item. */
    private static final String LOCAL_ID_PREFIX = "local-";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private static String newLocalId() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder(LOCAL_ID_PREFIX);
        for (byte x : b) {
            sb.append(String.format(java.util.Locale.ROOT, "%02x", x & 0xff));
        }
        return sb.toString();
    }

    /** ACK wait for a payload: {@link #ACK_TIMEOUT_MS} plus 1 s per 4 KiB of gzip (900 KiB gives 285 s). */
    static long ackTimeoutMs(int gzBytes) {
        return ACK_TIMEOUT_MS + (gzBytes / 4096) * 1000L;
    }

    public interface TimeoutScheduler {
        /** Runs {@code task} once after {@code delayMs}, on any thread. */
        void schedule(Runnable task, long delayMs);
    }

    public interface Sender {
        /** @return false when the message could not be sent (not connected). */
        boolean send(Mumble.RustpttLog m);
    }

    public interface Callback {
        /** @param errorOrNull null on success, otherwise the server's error or "disconnected". */
        void done(@Nullable String errorOrNull);
    }

    private static final class Item {
        final String reason;
        final byte[] gz;
        final String requestId;
        final Callback callback;
        int attempts;

        Item(String reason, byte[] gz, String requestId, Callback callback) {
            this.reason = reason;
            this.gz = gz;
            this.requestId = requestId;
            this.callback = callback;
        }
    }

    private final Sender mSender;
    private final ArrayDeque<Item> mQueue = new ArrayDeque<>();
    private final TimeoutScheduler mScheduler;
    private Item mInFlight;

    public LogUploadClient(@NonNull Sender sender, @NonNull TimeoutScheduler scheduler) {
        mSender = sender;
        mScheduler = scheduler;
    }

    public void upload(@NonNull String reason, @NonNull byte[] gz, @Nullable String requestId,
                       @NonNull Callback cb) {
        List<Runnable> completions = new ArrayList<>();
        synchronized (this) {
            Item added = new Item(reason, gz,
                    requestId == null || requestId.isEmpty() ? newLocalId() : requestId, cb);
            if (mQueue.size() < MAX_QUEUED || makeRoom(added, completions)) {
                mQueue.add(added);
                pump(completions);
            }
        }
        run(completions);
    }

    public void onMessage(@NonNull Mumble.RustpttLog m) {
        if (m.getKind() != Mumble.RustpttLog.Kind.ACK) {
            return;
        }
        List<Runnable> completions = new ArrayList<>();
        synchronized (this) {
            Item item = mInFlight;
            if (item == null || !item.requestId.equals(m.getRequestId())) {
                return;
            }
            mInFlight = null;
            String error = m.getError().isEmpty() ? null : m.getError();
            completions.add(() -> item.callback.done(error));
            pump(completions);
        }
        run(completions);
    }

    public void onDisconnected() {
        List<Runnable> completions = new ArrayList<>();
        synchronized (this) {
            if (mInFlight != null) {
                Item item = mInFlight;
                mInFlight = null;
                completions.add(() -> item.callback.done(ERR_DISCONNECTED));
            }
            Item item;
            while ((item = mQueue.poll()) != null) {
                Item failed = item;
                completions.add(() -> failed.callback.done(ERR_DISCONNECTED));
            }
        }
        run(completions);
    }

    /**
     * The queue is full: drops the oldest non-crash item, or when only crashes wait, the oldest
     * crash if {@code incoming} is a crash too. Caller holds the lock.
     *
     * @return false when {@code incoming} itself is rejected (its callback is already queued).
     */
    private boolean makeRoom(Item incoming, List<Runnable> completions) {
        Item victim = null;
        for (Item q : mQueue) {
            if (!isCrash(q)) {
                victim = q;
                break;
            }
        }
        if (victim == null) {
            if (!isCrash(incoming)) {
                completions.add(() -> incoming.callback.done(ERR_QUEUE_FULL));
                return false;
            }
            victim = mQueue.peekFirst();
        }
        mQueue.remove(victim);
        Item dropped = victim;
        completions.add(() -> dropped.callback.done(ERR_QUEUE_FULL));
        return true;
    }

    private static boolean isCrash(Item item) {
        return RemoteLogUploader.REASON_CRASH.equals(item.reason);
    }

    /** No ACK in time: resend, or give up after {@link #MAX_ATTEMPTS}. */
    private void onAckTimeout(Item item, int attemptsAtSchedule) {
        List<Runnable> completions = new ArrayList<>();
        synchronized (this) {
            if (mInFlight != item || item.attempts != attemptsAtSchedule) {
                return;
            }
            mInFlight = null;
            if (item.attempts < MAX_ATTEMPTS) {
                mQueue.addFirst(item);
            } else {
                completions.add(() -> item.callback.done(ERR_TIMEOUT));
            }
            pump(completions);
        }
        run(completions);
    }

    /** Sends the next queued upload if none is in flight. Caller holds the lock. */
    private void pump(List<Runnable> completions) {
        while (mInFlight == null && !mQueue.isEmpty()) {
            Item item = mQueue.poll();
            Mumble.RustpttLog msg = Mumble.RustpttLog.newBuilder()
                    .setKind(Mumble.RustpttLog.Kind.UPLOAD)
                    .setReason(item.reason)
                    .setData(ByteString.copyFrom(item.gz))
                    .setRequestId(item.requestId)
                    .build();
            if (mSender.send(msg)) {
                mInFlight = item;
                item.attempts++;
                final int attempts = item.attempts;
                mScheduler.schedule(() -> onAckTimeout(item, attempts), ackTimeoutMs(item.gz.length));
            } else {
                completions.add(() -> item.callback.done(ERR_DISCONNECTED));
            }
        }
    }

    private static void run(List<Runnable> completions) {
        for (Runnable r : completions) {
            r.run();
        }
    }

    /**
     * Gzips {@code text}; when the result exceeds {@code maxBytes} the beginning is dropped and
     * the end kept (the newest log lines matter most). The text is streamed into the compressor
     * so no second full-size copy is made.
     *
     * @return the gzip, or null if even the shrunken tail would not fit after 5 attempts.
     */
    @Nullable
    public static byte[] gzipTail(@NonNull String text, int maxBytes) {
        int start = 0;
        for (int attempt = 0; attempt < 5; attempt++) {
            byte[] gz;
            try {
                gz = gzip(text, start);
            } catch (IOException e) {
                return null;
            }
            if (gz.length <= maxBytes) {
                return gz;
            }
            int kept = text.length() - start;
            // Keep proportionally less, with a 10% margin, since the ratio varies along the text.
            long target = (long) kept * maxBytes / gz.length * 9 / 10;
            start = alignStart(text, text.length() - (int) Math.max(target, 1));
        }
        return null;
    }

    /** Moves {@code from} forward to a line start (within 4 KiB) and off a surrogate pair. */
    private static int alignStart(String text, int from) {
        int limit = Math.min(text.length(), from + 4096);
        for (int i = from; i < limit; i++) {
            if (text.charAt(i) == '\n') {
                return i + 1;
            }
        }
        if (from < text.length() && Character.isLowSurrogate(text.charAt(from))) {
            return from + 1;
        }
        return from;
    }

    private static byte[] gzip(String text, int start) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
        try (OutputStreamWriter w = new OutputStreamWriter(new GZIPOutputStream(baos), StandardCharsets.UTF_8)) {
            final int chunk = 16 * 1024;
            for (int i = start; i < text.length(); i += chunk) {
                w.write(text, i, Math.min(chunk, text.length() - i));
            }
        }
        return baos.toByteArray();
    }
}
