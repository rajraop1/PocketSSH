package com.pocketssh.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ServiceLifecycleStateTest {
    @Test
    public void startArrivingDuringStopIsHandledBySameWorker() {
        ServiceLifecycleState state = new ServiceLifecycleState();
        ServiceLifecycleState.Snapshot stop = state.requestStop(1);
        assertTrue(state.tryScheduleReconcile());

        ServiceLifecycleState.Snapshot start = state.requestStart(2);
        assertFalse(state.tryScheduleReconcile());
        assertFalse(state.canStopSelf(stop));

        ServiceLifecycleState.Snapshot next = state.finishIteration(stop);
        assertNotNull(next);
        assertTrue(next.desiredRunning());
        assertTrue(next.generation() == start.generation());
        assertNull(state.finishIteration(next));
    }

    @Test
    public void newerStartInvalidatesPostedStopSelf() {
        ServiceLifecycleState state = new ServiceLifecycleState();
        ServiceLifecycleState.Snapshot stop = state.requestStop(7);
        assertTrue(state.canStopSelf(stop));

        state.requestStart(8);
        assertFalse(state.canStopSelf(stop));
    }

    @Test
    public void startupFailurePreservesErrorUntilAUserCommandChangesState() {
        ServiceLifecycleState state = new ServiceLifecycleState();
        ServiceLifecycleState.Snapshot start = state.requestStart(11);
        ServiceLifecycleState.Snapshot failure = state.failStart(start);

        assertNotNull(failure);
        assertFalse(failure.desiredRunning());
        assertTrue(failure.preserveError());
        assertTrue(state.canStopSelf(failure));
        assertNull(state.failStart(start));

        ServiceLifecycleState.Snapshot restart = state.requestStart(12);
        assertTrue(restart.desiredRunning());
        assertFalse(restart.preserveError());
    }

    @Test
    public void destroyInvalidatesWorkAndPreventsNewScheduling() {
        ServiceLifecycleState state = new ServiceLifecycleState();
        ServiceLifecycleState.Snapshot start = state.requestStart(3);
        assertTrue(state.tryScheduleReconcile());

        ServiceLifecycleState.Snapshot destroyed = state.markDestroyed();
        assertTrue(destroyed.destroyed());
        assertFalse(state.isCurrentRunning(start));
        assertFalse(state.tryScheduleReconcile());
        assertNull(state.finishIteration(start));
    }
}
