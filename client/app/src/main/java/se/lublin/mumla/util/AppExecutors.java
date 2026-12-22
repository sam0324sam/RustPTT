package se.lublin.mumla.util;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared low-footprint thread pools for background I/O and scheduled maintenance tasks.
 * Prevents proliferating dedicated SingleThreadExecutors on memory-constrained devices
 * (e.g., Anysecu G393 with 391 MB RAM).
 */
public final class AppExecutors {
    private static final int IO_THREADS = 2;
    private static final int SCHEDULED_THREADS = 2;

    private static final ExecutorService IO_EXECUTOR = Executors.newFixedThreadPool(
            IO_THREADS,
            new NamedDaemonThreadFactory("MumlaIO-", Thread.NORM_PRIORITY - 1));

    private static final ScheduledExecutorService SCHEDULED_EXECUTOR = Executors.newScheduledThreadPool(
            SCHEDULED_THREADS,
            new NamedDaemonThreadFactory("MumlaSched-", Thread.NORM_PRIORITY - 1));

    private static volatile Handler sMainHandler;

    private AppExecutors() {
    }

    @NonNull
    public static ExecutorService io() {
        return IO_EXECUTOR;
    }

    @NonNull
    public static ScheduledExecutorService scheduled() {
        return SCHEDULED_EXECUTOR;
    }

    @NonNull
    public static Handler mainHandler() {
        Handler handler = sMainHandler;
        if (handler == null) {
            synchronized (AppExecutors.class) {
                handler = sMainHandler;
                if (handler == null) {
                    handler = new Handler(Looper.getMainLooper());
                    sMainHandler = handler;
                }
            }
        }
        return handler;
    }

    public static void runOnMain(@NonNull Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            mainHandler().post(runnable);
        }
    }

    private static final class NamedDaemonThreadFactory implements ThreadFactory {
        private final String mPrefix;
        private final int mPriority;
        private final AtomicInteger mCounter = new AtomicInteger(1);

        NamedDaemonThreadFactory(String prefix, int priority) {
            mPrefix = prefix;
            mPriority = priority;
        }

        @Override
        public Thread newThread(@NonNull Runnable r) {
            Thread t = new Thread(r, mPrefix + mCounter.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(mPriority);
            return t;
        }
    }
}
