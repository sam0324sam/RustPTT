package se.lublin.mumla.app;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight bounded background I/O executor for UI-layer tasks (config sync,
 * audio sample-rate probing). Core thread times out when idle
 * so RAM and thread overhead stay minimal on low-memory devices (Anysecu G393).
 */
public final class UiBackgroundExecutor {
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO_EXECUTOR = createExecutor();

    private UiBackgroundExecutor() {
    }

    private static ExecutorService createExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 2, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "MumlaUiIo");
                    t.setDaemon(true);
                    return t;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public static void execute(Runnable task) {
        IO_EXECUTOR.execute(task);
    }

    public static void postMain(Runnable task) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN_HANDLER.post(task);
        }
    }
}
