package com.pocketssh.app.monitor;

import android.net.TrafficStats;
import android.os.Process;
import android.os.SystemClock;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Samples this app UID's network counters once per second while the server is running. */
public final class TrafficMonitor implements AutoCloseable {
    private static final int HISTORY_SIZE = 60;

    private final Object lock = new Object();
    private final AtomicInteger activeSessions = new AtomicInteger();
    private final ScheduledExecutorService executor;
    private final long[] receivedHistory = new long[HISTORY_SIZE];
    private final long[] sentHistory = new long[HISTORY_SIZE];
    private final long startElapsedMillis = SystemClock.elapsedRealtime();

    private long baselineReceived;
    private long baselineSent;
    private long previousReceived;
    private long previousSent;
    private long previousSampleElapsedMillis;
    private int nextIndex;
    private int sampleCount;
    private volatile boolean closed;

    public TrafficMonitor() {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "pocketssh-traffic-monitor");
            thread.setDaemon(true);
            return thread;
        };
        executor = Executors.newSingleThreadScheduledExecutor(factory);
        baselineReceived = readReceived();
        baselineSent = readSent();
        previousReceived = baselineReceived;
        previousSent = baselineSent;
        previousSampleElapsedMillis = startElapsedMillis;
        publish(0L, 0L, baselineReceived, baselineSent, startElapsedMillis);
        executor.scheduleWithFixedDelay(this::sampleSafely, 1L, 1L, TimeUnit.SECONDS);
    }

    public void setActiveSessions(int count) {
        activeSessions.set(Math.max(0, count));
    }

    private void sampleSafely() {
        if (closed) {
            return;
        }
        try {
            long now = SystemClock.elapsedRealtime();
            long received = readReceived();
            long sent = readSent();
            long elapsed = Math.max(1L, now - previousSampleElapsedMillis);
            long receivedRate = Math.max(0L, received - previousReceived) * 1000L / elapsed;
            long sentRate = Math.max(0L, sent - previousSent) * 1000L / elapsed;
            previousReceived = received;
            previousSent = sent;
            previousSampleElapsedMillis = now;
            synchronized (lock) {
                receivedHistory[nextIndex] = receivedRate;
                sentHistory[nextIndex] = sentRate;
                nextIndex = (nextIndex + 1) % HISTORY_SIZE;
                sampleCount = Math.min(HISTORY_SIZE, sampleCount + 1);
            }
            publish(receivedRate, sentRate, received, sent, now);
        } catch (RuntimeException ignored) {
            // A metrics failure must never stop SSH. The next scheduled sample can recover.
        }
    }

    private void publish(
            long receivedRate,
            long sentRate,
            long currentReceived,
            long currentSent,
            long nowElapsed) {
        long[] received;
        long[] sent;
        synchronized (lock) {
            received = chronological(receivedHistory);
            sent = chronological(sentHistory);
        }
        MonitorState.publish(new MonitorSnapshot(
                System.currentTimeMillis(),
                receivedRate,
                sentRate,
                Math.max(0L, currentReceived - baselineReceived),
                Math.max(0L, currentSent - baselineSent),
                activeSessions.get(),
                Math.max(0L, nowElapsed - startElapsedMillis),
                true,
                received,
                sent));
    }

    private long[] chronological(long[] ring) {
        long[] result = new long[sampleCount];
        int oldest = sampleCount == HISTORY_SIZE ? nextIndex : 0;
        for (int index = 0; index < sampleCount; index++) {
            result[index] = ring[(oldest + index) % HISTORY_SIZE];
        }
        return result;
    }

    private static long readReceived() {
        long value = TrafficStats.getUidRxBytes(Process.myUid());
        return value == TrafficStats.UNSUPPORTED ? 0L : Math.max(0L, value);
    }

    private static long readSent() {
        long value = TrafficStats.getUidTxBytes(Process.myUid());
        return value == TrafficStats.UNSUPPORTED ? 0L : Math.max(0L, value);
    }

    @Override
    public void close() {
        closed = true;
        executor.shutdownNow();
        MonitorState.publish(MonitorSnapshot.idle(System.currentTimeMillis()));
    }
}
