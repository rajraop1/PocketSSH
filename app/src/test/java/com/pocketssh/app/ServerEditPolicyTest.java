package com.pocketssh.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.pocketssh.app.server.ServerSnapshot;

import org.junit.Test;

public final class ServerEditPolicyTest {
    @Test
    public void usersAndFoldersAreEditableWhileRunning() {
        assertTrue(ServerEditPolicy.canEditUsersAndFolders(ServerSnapshot.Status.RUNNING));
        assertTrue(ServerEditPolicy.canEditUsersAndFolders(ServerSnapshot.Status.STOPPED));
        assertTrue(ServerEditPolicy.canEditUsersAndFolders(ServerSnapshot.Status.ERROR));
        assertFalse(ServerEditPolicy.canEditUsersAndFolders(ServerSnapshot.Status.STARTING));
        assertFalse(ServerEditPolicy.canEditUsersAndFolders(ServerSnapshot.Status.STOPPING));
    }

    @Test
    public void portAndTunnelingAreEditableWhileRunning() {
        assertTrue(ServerEditPolicy.canEditPortAndTunneling(ServerSnapshot.Status.STOPPED));
        assertTrue(ServerEditPolicy.canEditPortAndTunneling(ServerSnapshot.Status.ERROR));
        assertTrue(ServerEditPolicy.canEditPortAndTunneling(ServerSnapshot.Status.RUNNING));
        assertFalse(ServerEditPolicy.canEditPortAndTunneling(ServerSnapshot.Status.STARTING));
        assertFalse(ServerEditPolicy.canEditPortAndTunneling(ServerSnapshot.Status.STOPPING));
    }
}
