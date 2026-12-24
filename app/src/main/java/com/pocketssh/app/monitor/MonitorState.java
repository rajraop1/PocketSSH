package com.pocketssh.app.monitor;

import android.os.Handler;
import android.os.Looper;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/** Observable in-process monitor data for the graph and numeric metric cards. */
public final class MonitorState {
    public interface Listener {
        void onMonitorChanged(MonitorSnapshot snapshot);
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static volatile MonitorSnapshot snapshot =
            MonitorSnapshot.idle(System.currentTimeMillis());

    private MonitorState() {
    }

    public static MonitorSnapshot get() {
        return snapshot;
    }

    public static void publish(MonitorSnapshot value) {
        snapshot = value;
        MAIN_HANDLER.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onMonitorChanged(value);
            }
        });
    }

    public static void addListener(Listener listener) {
        LISTENERS.add(listener);
        MAIN_HANDLER.post(() -> listener.onMonitorChanged(snapshot));
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }
}
