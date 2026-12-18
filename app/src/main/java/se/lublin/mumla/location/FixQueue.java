package se.lublin.mumla.location;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import se.lublin.humla.net.RustpttPingPayloadProvider;
import se.lublin.humla.protobuf.Mumble;

/**
 * Persistent queue of location fixes waiting for a server ack. The ping thread and the main thread
 * only touch the in-memory copy; every disk write is handed to the {@code io} executor.
 */
public final class FixQueue implements RustpttPingPayloadProvider {
    public static final int MAX_QUEUE = 200;

    public static final String PREFS_NAME = "mumla_gps_beacon_prefs";
    public static final String KEY_QUEUE = "rustptt_fix_queue_v1";
    public static final String KEY_SEQ = "rustptt_fix_seq";
    private static final String LEGACY_KEY_QUEUE = "pending_gps_points_v2";

    public interface Store {
        String load();

        void save(String json);

        long loadSeq();

        void saveSeq(long seq);
    }

    /** SharedPreferences-backed store; drops the pre-RustPTT queue without converting it. */
    public static final class PrefsStore implements Store {
        private final SharedPreferences mPrefs;

        public PrefsStore(SharedPreferences prefs) {
            mPrefs = prefs;
            if (prefs.contains(LEGACY_KEY_QUEUE)) {
                prefs.edit().remove(LEGACY_KEY_QUEUE).apply();
            }
        }

        @Override
        public String load() {
            return mPrefs.getString(KEY_QUEUE, null);
        }

        @Override
        public void save(String json) {
            mPrefs.edit().putString(KEY_QUEUE, json).apply();
        }

        @Override
        public long loadSeq() {
            return mPrefs.getLong(KEY_SEQ, 0L);
        }

        @Override
        public void saveSeq(long seq) {
            mPrefs.edit().putLong(KEY_SEQ, seq).apply();
        }
    }

    private static final class Entry {
        final long seq;
        final long timeMs;
        final int latE7;
        final int lonE7;
        final Integer accDm;
        final Integer altM;
        final int source;

        Entry(long seq, long timeMs, int latE7, int lonE7, Integer accDm, Integer altM, int source) {
            this.seq = seq;
            this.timeMs = timeMs;
            this.latE7 = latE7;
            this.lonE7 = lonE7;
            this.accDm = accDm;
            this.altM = altM;
            this.source = source;
        }

        Mumble.RustpttFix toProto() {
            Mumble.RustpttFix.Builder b = Mumble.RustpttFix.newBuilder()
                    .setSeq(seq).setTimeMs(timeMs).setLatE7(latE7).setLonE7(lonE7).setSource(source);
            if (accDm != null) {
                b.setAccDm(accDm);
            }
            if (altM != null) {
                b.setAltM(altM);
            }
            return b.build();
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("s", seq).put("t", timeMs).put("la", latE7).put("lo", lonE7).put("src", source);
            if (accDm != null) {
                o.put("a", accDm.intValue());
            }
            if (altM != null) {
                o.put("h", altM.intValue());
            }
            return o;
        }

        static Entry fromJson(JSONObject o) {
            return new Entry(o.optLong("s"), o.optLong("t"), o.optInt("la"), o.optInt("lo"),
                    o.has("a") ? Integer.valueOf(o.optInt("a")) : null,
                    o.has("h") ? Integer.valueOf(o.optInt("h")) : null,
                    o.optInt("src"));
        }
    }

    private final Store mStore;
    private final Executor mIo;
    private final Object mLock = new Object();
    private final Object mWriteLock = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean mDirty = new java.util.concurrent.atomic.AtomicBoolean();
    private final ArrayList<Entry> mQueue = new ArrayList<>();
    private long mSeq;
    private Entry mLastAdded;
    private volatile Supplier<Mumble.RustpttHealth> mHealthSupplier;

    public FixQueue(Store store, Executor io) {
        mStore = store;
        mIo = io;
        mSeq = store.loadSeq();
        String json = store.load();
        if (json != null && !json.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    Entry e = Entry.fromJson(arr.getJSONObject(i));
                    mQueue.add(e);
                    mSeq = Math.max(mSeq, e.seq);
                }
            } catch (JSONException e) {
                mQueue.clear();
            }
        }
        while (mQueue.size() > MAX_QUEUE) {
            mQueue.remove(0);
        }
        if (!mQueue.isEmpty()) {
            mLastAdded = mQueue.get(mQueue.size() - 1);
        }
    }

    public void setHealthSupplier(Supplier<Mumble.RustpttHealth> s) {
        mHealthSupplier = s;
    }

    /** @return false when an identical last-known point was already queued. */
    public boolean add(long timeMs, double lat, double lon, Float accM, Double altM, int source) {
        int latE7 = (int) Math.round(lat * 1e7);
        int lonE7 = (int) Math.round(lon * 1e7);
        Integer accDm = accM != null ? Integer.valueOf(Math.round(accM * 10f)) : null;
        Integer alt = altM != null ? Integer.valueOf((int) Math.round(altM)) : null;
        synchronized (mLock) {
            Entry last = mLastAdded;
            if (source == 2 && last != null && last.timeMs == timeMs
                    && last.latE7 == latE7 && last.lonE7 == lonE7) {
                return false;
            }
            Entry e = new Entry(++mSeq, timeMs, latE7, lonE7, accDm, alt, source);
            mLastAdded = e;
            mQueue.add(e);
            while (mQueue.size() > MAX_QUEUE) {
                mQueue.remove(0);
            }
        }
        persistSoon();
        return true;
    }

    public int size() {
        synchronized (mLock) {
            return mQueue.size();
        }
    }

    @Override
    public List<Mumble.RustpttFix> pendingFixes(int max) {
        synchronized (mLock) {
            int n = Math.min(Math.max(0, max), mQueue.size());
            ArrayList<Mumble.RustpttFix> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                out.add(mQueue.get(i).toProto());
            }
            return out;
        }
    }

    @Override
    public Mumble.RustpttHealth health() {
        Supplier<Mumble.RustpttHealth> s = mHealthSupplier;
        return s == null ? null : s.get();
    }

    @Override
    public void onFixAck(long ackSeq) {
        synchronized (mLock) {
            int before = mQueue.size();
            mQueue.removeIf(e -> e.seq <= ackSeq);
            if (mQueue.size() == before) {
                return;
            }
        }
        persistSoon();
    }

    private String serializeLocked() {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : mQueue) {
                arr.put(e.toJson());
            }
        } catch (JSONException ignored) {
            // Cannot happen: only primitive values are written.
        }
        return arr.toString();
    }

    /**
     * Queues one save; bursts coalesce. The task snapshots the state current at run time, so the
     * order in which io tasks execute can never leave a stale queue or an older seq on disk.
     */
    private void persistSoon() {
        if (!mDirty.compareAndSet(false, true)) {
            return;
        }
        mIo.execute(() -> {
            synchronized (mWriteLock) {
                mDirty.set(false);
                String json;
                long seq;
                synchronized (mLock) {
                    json = serializeLocked();
                    seq = mSeq;
                }
                mStore.save(json);
                mStore.saveSeq(seq);
            }
        });
    }
}
