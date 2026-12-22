/*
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

package se.lublin.humla.net;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.protobuf.Mumble;

/**
 * Ping round-trip statistics of one connection, moved out of {@link HumlaConnection} unchanged:
 * the latest TCP and UDP round trip, their 1/8 exponential moving average and mean deviation,
 * and the pong counts. The connection reports them back to the server in every Ping.
 * Written by the network threads, read by any thread.
 */
final class PingStats {
    private volatile long mLastUDPPing;
    private volatile long mLastTCPPing;
    private final AtomicLong mTcpRttAvgUs = new AtomicLong(0);
    private final AtomicLong mTcpRttVarUs = new AtomicLong(0);
    private final AtomicLong mUdpRttAvgUs = new AtomicLong(0);
    private final AtomicLong mUdpRttVarUs = new AtomicLong(0);
    private final AtomicInteger mTcpPingCount = new AtomicInteger(0);
    private final AtomicInteger mUdpPingCount = new AtomicInteger(0);

    /** A TCP pong came back after {@code rttUs}. */
    void recordTcpRtt(long rttUs) {
        mLastTCPPing = rttUs;
        mTcpPingCount.incrementAndGet();
        updateRttEma(mTcpRttAvgUs, mTcpRttVarUs, rttUs);
    }

    /** A UDP pong came back after {@code rttUs}. */
    void recordUdpRtt(long rttUs) {
        mLastUDPPing = rttUs;
        mUdpPingCount.incrementAndGet();
        updateRttEma(mUdpRttAvgUs, mUdpRttVarUs, rttUs);
    }

    /** Copies the statistics into an outgoing Ping (milliseconds for the averages). */
    void fillPing(Mumble.Ping.Builder pb) {
        pb.setUdpPackets(mUdpPingCount.get());
        pb.setTcpPackets(mTcpPingCount.get());
        pb.setUdpPingAvg(mUdpRttAvgUs.get() / 1000.0f);
        pb.setUdpPingVar(mUdpRttVarUs.get() / 1000.0f);
        pb.setTcpPingAvg(mTcpRttAvgUs.get() / 1000.0f);
        pb.setTcpPingVar(mTcpRttVarUs.get() / 1000.0f);
    }

    long lastTcpRttUs() {
        return mLastTCPPing;
    }

    long lastUdpRttUs() {
        return mLastUDPPing;
    }

    long tcpRttAvgUs() {
        return mTcpRttAvgUs.get();
    }

    long udpRttAvgUs() {
        return mUdpRttAvgUs.get();
    }

    private static void updateRttEma(AtomicLong avgUs, AtomicLong varUs, long sampleUs) {
        long prevAvg = avgUs.get();
        if (prevAvg == 0L) {
            avgUs.lazySet(sampleUs);
            varUs.lazySet(0L);
            return;
        }
        long nextAvg = (prevAvg * 7L + sampleUs) / 8L;
        long diff = Math.abs(sampleUs - prevAvg);
        long prevVar = varUs.get();
        long nextVar = (prevVar * 7L + diff) / 8L;
        avgUs.lazySet(nextAvg);
        varUs.lazySet(nextVar);
    }
}
