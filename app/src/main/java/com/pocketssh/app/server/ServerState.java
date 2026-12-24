package com.pocketssh.app.server;

import android.os.Handler;
import android.os.Looper;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/** In-process observable state. The foreground service and UI share one app process. */
public final class ServerState {
    public interface Listener {
        void onServerStateChanged(ServerSnapshot snapshot);
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static volatile ServerSnapshot snapshot = ServerSnapshot.stopped();

    private ServerState() {
    }

    public static ServerSnapshot get() {
        return snapshot;
    }

    public static void publish(ServerSnapshot newSnapshot) {
        snapshot = newSnapshot;
        MAIN_HANDLER.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onServerStateChanged(newSnapshot);
            }
        });
    }

    public static void addListener(Listener listener) {
        LISTENERS.add(listener);
        MAIN_HANDLER.post(() -> listener.onServerStateChanged(snapshot));
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }
}
