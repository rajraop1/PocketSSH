package com.pocketssh.app.server;

/** Immutable current server state shared with the activity. */
public final class ServerSnapshot {
    public enum Status {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        ERROR
    }

    private final Status status;
    private final String message;
    private final String host;
    private final int port;
    private final long startedAtMillis;
    private final int activeSessions;

    public ServerSnapshot(
            Status status,
            String message,
            String host,
            int port,
            long startedAtMillis,
            int activeSessions) {
        this.status = status;
        this.message = message == null ? "" : message;
        this.host = host == null ? "" : host;
        this.port = port;
        this.startedAtMillis = startedAtMillis;
        this.activeSessions = Math.max(0, activeSessions);
    }

    public static ServerSnapshot stopped() {
        return new ServerSnapshot(Status.STOPPED, "Server stopped", "", 0, 0L, 0);
    }

    public Status status() {
        return status;
    }

    public String message() {
        return message;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public long startedAtMillis() {
        return startedAtMillis;
    }

    public int activeSessions() {
        return activeSessions;
    }

    public boolean isRunning() {
        return status == Status.RUNNING || status == Status.STARTING;
    }

    public ServerSnapshot withActiveSessions(int count) {
        return new ServerSnapshot(status, message, host, port, startedAtMillis, count);
    }
}
