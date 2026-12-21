package se.lublin.humla.audio;

import java.util.ArrayDeque;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Encoded voice packets on their way to the transport. While the transport can take them they
 * go out at once, on the caller's thread, with no pacing; while it cannot (no network, the
 * connection not synchronized) they wait, in order, and are flushed the moment it can again.
 * The packets already carry their sequence numbers, so a late flush still plays in order at
 * the receiver's jitter buffer. Bounded: past {@code capacity} packets the oldest is dropped.
 * A dead server (liveness probe) drops everything.
 *
 * <p>Thread-safe: the record thread offers, a retry thread flushes. Every send happens under
 * one lock, so packets leave in the order they were offered.
 */
public final class VoiceSendQueue {
    public interface Transport {
        /** The connection can take a packet now. */
        boolean isReady();

        void send(byte[] data, int length);
    }

    /** Runs a flush again later while packets wait for the transport. */
    public interface RetryScheduler {
        void scheduleRetry(Runnable flush, long delayMs);
    }

    public interface Listener {
        /** A packet left; {@code queuedBefore} packets were still waiting ahead of the next. */
        void onPacketSent(long nanoTime, int queuedBefore);
    }

    /** How often a waiting queue checks whether the transport is ready again. */
    public static final long RETRY_INTERVAL_MS = 20L;

    private final Transport mTransport;
    private final RetryScheduler mScheduler;
    private final int mCapacity;
    private final ArrayDeque<byte[]> mQueue = new ArrayDeque<>();
    private final ReentrantLock mSendLock = new ReentrantLock();
    private volatile Listener mListener;
    private boolean mRetryScheduled;
    private int mHighWater;
    private long mDropped;

    public VoiceSendQueue(Transport transport, RetryScheduler scheduler, int capacityPackets) {
        mTransport = transport;
        mScheduler = scheduler;
        mCapacity = Math.max(1, capacityPackets);
    }

    /** Packets for {@code ms} of audio at {@code packetMs} per packet. */
    public static int packetsFor(long ms, long packetMs) {
        return (int) Math.max(1L, (ms + packetMs - 1) / Math.max(1L, packetMs));
    }

    public void setListener(Listener listener) {
        mListener = listener;
    }

    /** Queues a copy of the packet and sends what the transport can take now. */
    public void offer(byte[] data, int length) {
        if (mSendLock.tryLock()) {
            try {
                boolean direct;
                synchronized (mQueue) {
                    direct = mQueue.isEmpty() && mTransport.isReady();
                }
                if (direct) {
                    // Healthy path: nothing waiting, so no copy and no reordering risk.
                    mTransport.send(data, length);
                    Listener l = mListener;
                    if (l != null) {
                        l.onPacketSent(System.nanoTime(), 0);
                    }
                    return;
                }
            } finally {
                mSendLock.unlock();
            }
        }
        byte[] copy = new byte[length];
        System.arraycopy(data, 0, copy, 0, length);
        synchronized (mQueue) {
            if (mQueue.size() >= mCapacity) {
                mQueue.pollFirst();
                mDropped++;
            }
            mQueue.addLast(copy);
        }
        flush();
    }

    /** Sends queued packets in order while the transport is ready. */
    public void flush() {
        if (!mSendLock.tryLock()) {
            return; // the holder loops until the queue is empty or the transport is not ready
        }
        boolean blocked = false;
        try {
            while (true) {
                byte[] next;
                int behind;
                synchronized (mQueue) {
                    next = mQueue.peekFirst();
                    if (next == null) {
                        break;
                    }
                    if (!mTransport.isReady()) {
                        blocked = true;
                        // High-water mark = packets held back by the transport (0 while healthy).
                        mHighWater = Math.max(mHighWater, mQueue.size());
                        break;
                    }
                    mQueue.pollFirst();
                    behind = mQueue.size();
                }
                mTransport.send(next, next.length);
                Listener l = mListener;
                if (l != null) {
                    l.onPacketSent(System.nanoTime(), behind);
                }
            }
        } finally {
            mSendLock.unlock();
        }
        synchronized (mQueue) {
            if (mQueue.isEmpty()) {
                return;
            }
            if (!blocked) {
                // Offered while we held the lock (its tryLock failed): send it now, not later.
                blocked = !mTransport.isReady();
            }
            if (blocked) {
                if (mRetryScheduled) {
                    return;
                }
                mRetryScheduled = true;
            }
        }
        if (!blocked) {
            flush();
            return;
        }
        mScheduler.scheduleRetry(() -> {
            synchronized (mQueue) {
                mRetryScheduled = false;
            }
            flush();
        }, RETRY_INTERVAL_MS);
    }

    /** Drops every waiting packet (dead server). @return how many were dropped */
    public int dropAll() {
        synchronized (mQueue) {
            int n = mQueue.size();
            mQueue.clear();
            mDropped += n;
            return n;
        }
    }

    public int size() {
        synchronized (mQueue) {
            return mQueue.size();
        }
    }

    /** Most packets left waiting for the transport since the last call; resets it. */
    public int takeHighWater() {
        synchronized (mQueue) {
            int hw = mHighWater;
            mHighWater = mQueue.size();
            return hw;
        }
    }

    public long droppedPackets() {
        synchronized (mQueue) {
            return mDropped;
        }
    }
}
