package com.pocketssh.app;

import com.pocketssh.app.server.ServerSnapshot;

/** Keeps UI edit availability consistent with the server lifecycle. */
final class ServerEditPolicy {
    private ServerEditPolicy() {
    }

    static boolean canEditUsersAndFolders(ServerSnapshot.Status status) {
        return status != ServerSnapshot.Status.STARTING
                && status != ServerSnapshot.Status.STOPPING;
    }

    static boolean canEditPortAndTunneling(ServerSnapshot.Status status) {
        return status != ServerSnapshot.Status.STARTING
                && status != ServerSnapshot.Status.STOPPING;
    }
}
