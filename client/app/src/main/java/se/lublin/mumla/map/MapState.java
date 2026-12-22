package se.lublin.mumla.map;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import se.lublin.humla.protobuf.Mumble;

/**
 * Process-wide map data: the merged location book and the subscription. Messages are merged on a
 * single background thread; listeners are told on the main thread.
 */
public final class MapState {
    private static final MapState INSTANCE = new MapState();

    public static MapState get() {
        return INSTANCE;
    }

    private final LocationBook book = new LocationBook();
    private volatile LocationSubscription.Sender sender = m -> false;
    private final LocationSubscription subscription =
            new LocationSubscription(m -> sender.send(m), SystemClock::elapsedRealtime);
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "map-state");
        t.setDaemon(true);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());

    private MapState() {
    }

    public LocationBook book() {
        return book;
    }

    public LocationSubscription subscription() {
        return subscription;
    }

    /** The service installs how messages reach the server; until then nothing is sent. */
    public void setSender(LocationSubscription.Sender sender) {
        this.sender = sender != null ? sender : m -> false;
    }

    public void addListener(Runnable onChanged) {
        listeners.add(onChanged);
    }

    public void removeListener(Runnable onChanged) {
        listeners.remove(onChanged);
    }

    /**
     * The service connected to {@code serverKey}. Runs on the merge thread, so messages of the
     * previous server are processed first; a different server clears the book.
     */
    public void onServerConnected(String serverKey) {
        executor.execute(() -> {
            if (book.setServer(serverKey)) {
                notifyListeners();
            }
        });
    }

    private void notifyListeners() {
        main.post(() -> {
            for (Runnable l : listeners) {
                l.run();
            }
        });
    }

    /** Merges a SNAPSHOT or UPDATE off the main thread; listeners run on the main thread if it changed. */
    public void onLocationMessage(Mumble.RustpttLocation m) {
        executor.execute(() -> {
            if (book.apply(m)) {
                notifyListeners();
            }
        });
    }
}
