package com.pocketssh.app;

/**
 * Serialized desired state for {@link SshServerService}.
 *
 * <p>Android start IDs order service commands, while the generation also orders internal
 * transitions such as a failed startup. The service holds this object's monitor while it
 * publishes the matching user-visible state so a stale worker cannot publish after a newer
 * command.</p>
 */
final class ServiceLifecycleState {
    private long generation;
    private int latestStartId;
    private boolean desiredRunning;
    private boolean preserveError;
    private boolean reconcileScheduled;
    private boolean destroyed;

    synchronized Snapshot requestStart(int startId) {
        requireStartId(startId);
        generation++;
        latestStartId = startId;
        desiredRunning = true;
        preserveError = false;
        return snapshot();
    }

    synchronized Snapshot requestStop(int startId) {
        requireStartId(startId);
        generation++;
        latestStartId = startId;
        desiredRunning = false;
        preserveError = false;
        return snapshot();
    }

    /** Converts the current start request into an error-preserving stop request. */
    synchronized Snapshot failStart(Snapshot attemptedStart) {
        if (!isCurrent(attemptedStart) || !desiredRunning || destroyed) {
            return null;
        }
        generation++;
        desiredRunning = false;
        preserveError = true;
        return snapshot();
    }

    synchronized boolean tryScheduleReconcile() {
        if (destroyed || reconcileScheduled) {
            return false;
        }
        reconcileScheduled = true;
        return true;
    }

    synchronized Snapshot current() {
        return snapshot();
    }

    /**
     * Completes one worker iteration. A newer request is returned to the same worker, avoiding
     * the lost-wakeup window between checking the desired state and clearing the scheduled bit.
     */
    synchronized Snapshot finishIteration(Snapshot handled) {
        if (destroyed) {
            reconcileScheduled = false;
            return null;
        }
        if (handled == null || handled.generation != generation) {
            return snapshot();
        }
        reconcileScheduled = false;
        return null;
    }

    synchronized boolean isCurrentRunning(Snapshot expected) {
        return isCurrent(expected) && desiredRunning && !destroyed;
    }

    synchronized boolean isCurrentStopped(Snapshot expected) {
        return isCurrent(expected) && !desiredRunning && !destroyed;
    }

    synchronized boolean canStopSelf(Snapshot expected) {
        return isCurrentStopped(expected) && expected.startId == latestStartId;
    }

    synchronized Snapshot markDestroyed() {
        generation++;
        desiredRunning = false;
        destroyed = true;
        reconcileScheduled = false;
        return snapshot();
    }

    private boolean isCurrent(Snapshot expected) {
        return expected != null && expected.generation == generation;
    }

    private Snapshot snapshot() {
        return new Snapshot(
                generation,
                latestStartId,
                desiredRunning,
                preserveError,
                destroyed);
    }

    private static void requireStartId(int startId) {
        if (startId < 1) {
            throw new IllegalArgumentException("startId must be positive");
        }
    }

    static final class Snapshot {
        private final long generation;
        private final int startId;
        private final boolean desiredRunning;
        private final boolean preserveError;
        private final boolean destroyed;

        private Snapshot(
                long generation,
                int startId,
                boolean desiredRunning,
                boolean preserveError,
                boolean destroyed) {
            this.generation = generation;
            this.startId = startId;
            this.desiredRunning = desiredRunning;
            this.preserveError = preserveError;
            this.destroyed = destroyed;
        }

        long generation() {
            return generation;
        }

        int startId() {
            return startId;
        }

        boolean desiredRunning() {
            return desiredRunning;
        }

        boolean preserveError() {
            return preserveError;
        }

        boolean destroyed() {
            return destroyed;
        }
    }
}
