package com.pocketssh.app.monitor;

import java.util.Arrays;
import java.util.Objects;

/**
 * An immutable point-in-time view of the SSH server's network activity.
 *
 * <p>Byte counts are application-level measurements supplied by the monitor repository. They do
 * not imply that traffic came from a particular network interface.</p>
 */
public final class MonitorSnapshot {
    private final long timestampMillis;
    private final long receivedBytesPerSecond;
    private final long sentBytesPerSecond;
    private final long totalReceivedBytes;
    private final long totalSentBytes;
    private final int activeSessions;
    private final long uptimeMillis;
    private final boolean serverRunning;
    private final long[] receivedHistoryBytesPerSecond;
    private final long[] sentHistoryBytesPerSecond;

    public MonitorSnapshot(
            long timestampMillis,
            long receivedBytesPerSecond,
            long sentBytesPerSecond,
            long totalReceivedBytes,
            long totalSentBytes,
            int activeSessions,
            boolean serverRunning) {
        this(
                timestampMillis,
                receivedBytesPerSecond,
                sentBytesPerSecond,
                totalReceivedBytes,
                totalSentBytes,
                activeSessions,
                0L,
                serverRunning,
                new long[0],
                new long[0]);
    }

    public MonitorSnapshot(
            long timestampMillis,
            long receivedBytesPerSecond,
            long sentBytesPerSecond,
            long totalReceivedBytes,
            long totalSentBytes,
            int activeSessions,
            long uptimeMillis,
            boolean serverRunning,
            long[] receivedHistoryBytesPerSecond,
            long[] sentHistoryBytesPerSecond) {
        this.timestampMillis = requireNonNegative(timestampMillis, "timestampMillis");
        this.receivedBytesPerSecond =
                requireNonNegative(receivedBytesPerSecond, "receivedBytesPerSecond");
        this.sentBytesPerSecond = requireNonNegative(sentBytesPerSecond, "sentBytesPerSecond");
        this.totalReceivedBytes = requireNonNegative(totalReceivedBytes, "totalReceivedBytes");
        this.totalSentBytes = requireNonNegative(totalSentBytes, "totalSentBytes");
        if (activeSessions < 0) {
            throw new IllegalArgumentException("activeSessions must not be negative");
        }
        this.activeSessions = activeSessions;
        this.uptimeMillis = requireNonNegative(uptimeMillis, "uptimeMillis");
        this.serverRunning = serverRunning;
        if (receivedHistoryBytesPerSecond == null || sentHistoryBytesPerSecond == null) {
            throw new NullPointerException("History arrays must not be null");
        }
        if (receivedHistoryBytesPerSecond.length != sentHistoryBytesPerSecond.length) {
            throw new IllegalArgumentException("Receive and send histories must have equal length");
        }
        this.receivedHistoryBytesPerSecond = validateAndCopyHistory(
                receivedHistoryBytesPerSecond, "receivedHistoryBytesPerSecond");
        this.sentHistoryBytesPerSecond = validateAndCopyHistory(
                sentHistoryBytesPerSecond, "sentHistoryBytesPerSecond");
    }

    public static MonitorSnapshot idle(long timestampMillis) {
        return new MonitorSnapshot(
                timestampMillis, 0L, 0L, 0L, 0L, 0, 0L, false, new long[0], new long[0]);
    }

    public long getTimestampMillis() {
        return timestampMillis;
    }

    public long getReceivedBytesPerSecond() {
        return receivedBytesPerSecond;
    }

    /** Conventional network-metrics alias for {@link #getReceivedBytesPerSecond()}. */
    public long getRxBytesPerSecond() {
        return receivedBytesPerSecond;
    }

    public long getSentBytesPerSecond() {
        return sentBytesPerSecond;
    }

    /** Conventional network-metrics alias for {@link #getSentBytesPerSecond()}. */
    public long getTxBytesPerSecond() {
        return sentBytesPerSecond;
    }

    public long getTotalReceivedBytes() {
        return totalReceivedBytes;
    }

    public long getTotalRxBytes() {
        return totalReceivedBytes;
    }

    public long getTotalSentBytes() {
        return totalSentBytes;
    }

    public long getTotalTxBytes() {
        return totalSentBytes;
    }

    public long getCombinedBytesPerSecond() {
        return saturatingAdd(receivedBytesPerSecond, sentBytesPerSecond);
    }

    public long getTotalTransferredBytes() {
        return saturatingAdd(totalReceivedBytes, totalSentBytes);
    }

    public int getActiveSessions() {
        return activeSessions;
    }

    public long getUptimeMillis() {
        return uptimeMillis;
    }

    public boolean isServerRunning() {
        return serverRunning;
    }

    /** Returns a defensive copy ordered from oldest to newest. */
    public long[] getReceivedHistoryBytesPerSecond() {
        return receivedHistoryBytesPerSecond.clone();
    }

    /** Returns a defensive copy ordered from oldest to newest. */
    public long[] getSentHistoryBytesPerSecond() {
        return sentHistoryBytesPerSecond.clone();
    }

    public long[] getRxHistory() {
        return getReceivedHistoryBytesPerSecond();
    }

    public long[] getTxHistory() {
        return getSentHistoryBytesPerSecond();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof MonitorSnapshot)) {
            return false;
        }
        MonitorSnapshot that = (MonitorSnapshot) other;
        return timestampMillis == that.timestampMillis
                && receivedBytesPerSecond == that.receivedBytesPerSecond
                && sentBytesPerSecond == that.sentBytesPerSecond
                && totalReceivedBytes == that.totalReceivedBytes
                && totalSentBytes == that.totalSentBytes
                && activeSessions == that.activeSessions
                && uptimeMillis == that.uptimeMillis
                && serverRunning == that.serverRunning
                && Arrays.equals(
                        receivedHistoryBytesPerSecond, that.receivedHistoryBytesPerSecond)
                && Arrays.equals(sentHistoryBytesPerSecond, that.sentHistoryBytesPerSecond);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(
                timestampMillis,
                receivedBytesPerSecond,
                sentBytesPerSecond,
                totalReceivedBytes,
                totalSentBytes,
                activeSessions,
                uptimeMillis,
                serverRunning);
        result = 31 * result + Arrays.hashCode(receivedHistoryBytesPerSecond);
        result = 31 * result + Arrays.hashCode(sentHistoryBytesPerSecond);
        return result;
    }

    @Override
    public String toString() {
        return "MonitorSnapshot{"
                + "timestampMillis=" + timestampMillis
                + ", receivedBytesPerSecond=" + receivedBytesPerSecond
                + ", sentBytesPerSecond=" + sentBytesPerSecond
                + ", totalReceivedBytes=" + totalReceivedBytes
                + ", totalSentBytes=" + totalSentBytes
                + ", activeSessions=" + activeSessions
                + ", uptimeMillis=" + uptimeMillis
                + ", serverRunning=" + serverRunning
                + ", receivedHistoryBytesPerSecond="
                + Arrays.toString(receivedHistoryBytesPerSecond)
                + ", sentHistoryBytesPerSecond=" + Arrays.toString(sentHistoryBytesPerSecond)
                + '}';
    }

    private static long requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    private static long[] validateAndCopyHistory(long[] source, String name) {
        long[] copy = source.clone();
        for (long value : copy) {
            requireNonNegative(value, name);
        }
        return copy;
    }

    private static long saturatingAdd(long first, long second) {
        if (Long.MAX_VALUE - first < second) {
            return Long.MAX_VALUE;
        }
        return first + second;
    }
}
