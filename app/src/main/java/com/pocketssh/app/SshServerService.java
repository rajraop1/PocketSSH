package com.pocketssh.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.pocketssh.app.accounts.UserStore;
import com.pocketssh.app.monitor.TrafficMonitor;
import com.pocketssh.app.net.WifiAddress;
import com.pocketssh.app.server.PocketSshServer;
import com.pocketssh.app.server.ServerSnapshot;
import com.pocketssh.app.server.ServerState;
import com.pocketssh.app.storage.FolderAccessManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Foreground owner of the SSH server, CPU/Wi-Fi locks, and live monitor sampler. */
public final class SshServerService extends Service {
    public static final String ACTION_START = "com.pocketssh.app.action.START";
    public static final String ACTION_STOP = "com.pocketssh.app.action.STOP";

    private static final String CHANNEL_ID = "pocketssh_server";
    private static final int NOTIFICATION_ID = 21;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ServiceLifecycleState lifecycle = new ServiceLifecycleState();
    private final Object resourceLock = new Object();

    private ExecutorService worker;
    private PocketSshServer sshServer;
    private TrafficMonitor trafficMonitor;
    private PowerManager.WakeLock cpuWakeLock;
    private PowerManager.WakeLock screenWakeLock;
    private WifiManager.WifiLock wifiLock;

    public static void start(Context context) {
        Intent intent = new Intent(context, SshServerService.class).setAction(ACTION_START);
        context.startForegroundService(intent);
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, SshServerService.class).setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pocketssh-server-owner");
            thread.setDaemon(true);
            return thread;
        });
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            requestStop(startId);
            return START_NOT_STICKY;
        }
        requestStart(startId);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void requestStart(int startId) {
        synchronized (lifecycle) {
            lifecycle.requestStart(startId);
            ServerSnapshot current = ServerState.get();
            if (!hasInstalledRunningResources()) {
                ServerState.publish(new ServerSnapshot(
                        ServerSnapshot.Status.STARTING,
                        "Starting on Wi-Fi…",
                        "",
                        new AppPreferences(this).getPort(),
                        0L,
                        0));
                startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Starting SSH server…", false));
            } else {
                if (current.status() != ServerSnapshot.Status.RUNNING) {
                    current = new ServerSnapshot(
                            ServerSnapshot.Status.RUNNING,
                            "SSH and SFTP are available on Wi-Fi",
                            current.host(),
                            current.port(),
                            current.startedAtMillis(),
                            current.activeSessions());
                    ServerState.publish(current);
                }
                startForeground(
                        NOTIFICATION_ID,
                        buildNotification(
                                current.host() + ":" + current.port()
                                        + " • SSH and SFTP active",
                                true));
            }
        }
        scheduleReconcile();
    }

    private void requestStop(int startId) {
        synchronized (lifecycle) {
            lifecycle.requestStop(startId);
            ServerSnapshot current = ServerState.get();
            if (current.status() != ServerSnapshot.Status.STOPPED) {
                ServerState.publish(new ServerSnapshot(
                        ServerSnapshot.Status.STOPPING,
                        "Stopping SSH and SFTP…",
                        current.host(),
                        current.port(),
                        current.startedAtMillis(),
                        current.activeSessions()));
            }
        }
        scheduleReconcile();
    }

    private void scheduleReconcile() {
        synchronized (lifecycle) {
            if (!lifecycle.tryScheduleReconcile()) {
                return;
            }
        }
        try {
            worker.execute(this::reconcileOnWorker);
        } catch (RejectedExecutionException exception) {
            // onDestroy can shut down the executor between the state update and submission.
            synchronized (lifecycle) {
                lifecycle.markDestroyed();
            }
            cleanupInstalledResources();
        }
    }

    private void reconcileOnWorker() {
        ServiceLifecycleState.Snapshot requested;
        synchronized (lifecycle) {
            requested = lifecycle.current();
        }
        while (requested != null && !requested.destroyed()) {
            if (requested.desiredRunning()) {
                ensureRunning(requested);
            } else {
                ensureStopped(requested);
            }
            synchronized (lifecycle) {
                requested = lifecycle.finishIteration(requested);
            }
        }
    }

    private void ensureRunning(ServiceLifecycleState.Snapshot requested) {
        if (hasInstalledRunningResources()) {
            return;
        }
        cleanupInstalledResources();

        TrafficMonitor newMonitor = null;
        PocketSshServer newServer = null;
        boolean installed = false;
        try {
            UserStore users = new UserStore(this);
            if (!users.hasEnabledAccounts()) {
                throw new IllegalStateException(
                        "Enable at least one SSH user with a password or SSH key first.");
            }

            FolderAccessManager.AccessResult access =
                    FolderAccessManager.checkRawPathAccess(this);
            if (!access.isReady()) {
                throw new IllegalStateException(access.getMessage());
            }
            String host = WifiAddress.find(this);
            if (host == null) {
                throw new IllegalStateException("Connect the phone to Wi-Fi before starting.");
            }
            AppPreferences preferences = new AppPreferences(this);
            int port = preferences.getPort();

            newMonitor = new TrafficMonitor();
            newServer = new PocketSshServer(
                    this,
                    host,
                    port,
                    access.getRootDirectory().toPath(),
                    users,
                    newMonitor,
                    preferences.isSshTunnelingAllowed());
            newServer.start();
            acquireKeepAliveLocks();

            synchronized (lifecycle) {
                if (lifecycle.isCurrentRunning(requested)) {
                    synchronized (resourceLock) {
                        sshServer = newServer;
                        trafficMonitor = newMonitor;
                        installed = true;
                    }
                }
            }
            if (!installed) {
                closeResources(newServer, newMonitor);
                releaseKeepAliveLocks();
                return;
            }

            long startedAt = System.currentTimeMillis();
            ServerSnapshot running = new ServerSnapshot(
                    ServerSnapshot.Status.RUNNING,
                    "SSH and SFTP are available on Wi-Fi",
                    host,
                    port,
                    startedAt,
                    0);
            boolean published = false;
            synchronized (lifecycle) {
                if (lifecycle.isCurrentRunning(requested)) {
                    ServerState.publish(running);
                    updateNotification(
                            host + ":" + port + " • SSH and SFTP active", true);
                    published = true;
                }
            }
            if (!published) {
                cleanupInstalledResources();
            }
        } catch (Exception exception) {
            if (installed) {
                cleanupInstalledResources();
            } else {
                closeResources(newServer, newMonitor);
                releaseKeepAliveLocks();
            }
            publishStartFailure(requested, exception);
        }
    }

    private void ensureStopped(ServiceLifecycleState.Snapshot requested) {
        cleanupInstalledResources();
        synchronized (lifecycle) {
            if (!lifecycle.isCurrentStopped(requested)) {
                return;
            }
            if (!requested.preserveError()) {
                ServerState.publish(ServerSnapshot.stopped());
            }
        }
        postStopSelf(requested);
    }

    private void publishStartFailure(
            ServiceLifecycleState.Snapshot attemptedStart, Exception exception) {
        synchronized (lifecycle) {
            ServiceLifecycleState.Snapshot failure = lifecycle.failStart(attemptedStart);
            if (failure == null) {
                return;
            }
            String detail = exception.getMessage();
            if (detail == null || detail.trim().isEmpty()) {
                detail = exception.getClass().getSimpleName();
            }
            ServerState.publish(new ServerSnapshot(
                    ServerSnapshot.Status.ERROR,
                    detail,
                    "",
                    new AppPreferences(this).getPort(),
                    0L,
                    0));
        }
    }

    private void postStopSelf(ServiceLifecycleState.Snapshot requestedStop) {
        mainHandler.post(() -> {
            synchronized (lifecycle) {
                if (!lifecycle.canStopSelf(requestedStop)) {
                    return;
                }
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelfResult(requestedStop.startId());
            }
        });
    }

    private boolean hasInstalledRunningResources() {
        synchronized (resourceLock) {
            return sshServer != null
                    && trafficMonitor != null
                    && sshServer.isRunning();
        }
    }

    private void cleanupInstalledResources() {
        PocketSshServer server;
        TrafficMonitor monitor;
        synchronized (resourceLock) {
            server = sshServer;
            monitor = trafficMonitor;
            sshServer = null;
            trafficMonitor = null;
        }
        try {
            closeResources(server, monitor);
        } finally {
            releaseKeepAliveLocks();
        }
    }

    private static void closeResources(PocketSshServer server, TrafficMonitor monitor) {
        try {
            if (server != null) {
                server.close();
            }
        } finally {
            if (monitor != null) {
                monitor.close();
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    @SuppressWarnings("deprecation")
    private void acquireKeepAliveLocks() {
        synchronized (resourceLock) {
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null) {
                cpuWakeLock = power.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "PocketSSH:server-cpu");
                cpuWakeLock.setReferenceCounted(false);
                cpuWakeLock.acquire();

                // The user explicitly requested that the Android 10 phone not sleep while serving.
                screenWakeLock = power.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK, "PocketSSH:server-screen");
                screenWakeLock.setReferenceCounted(false);
                screenWakeLock.acquire();
            }
            WifiManager wifi = getSystemService(WifiManager.class);
            if (wifi != null) {
                wifiLock = wifi.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PocketSSH:server-wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }
    }

    private void releaseKeepAliveLocks() {
        synchronized (resourceLock) {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
            wifiLock = null;
            if (screenWakeLock != null && screenWakeLock.isHeld()) {
                screenWakeLock.release();
            }
            screenWakeLock = null;
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
            cpuWakeLock = null;
        }
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_description));
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text, boolean canStop) {
        PendingIntent openApp = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification_running))
                .setContentText(text)
                .setContentIntent(openApp)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
        if (canStop) {
            PendingIntent stop = PendingIntent.getService(
                    this,
                    1,
                    new Intent(this, SshServerService.class).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(
                    null, "Stop server", stop).build());
        }
        return builder.build();
    }

    private void updateNotification(String text, boolean canStop) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text, canStop));
        }
    }

    @Override
    public void onDestroy() {
        ServiceLifecycleState.Snapshot destroyed;
        synchronized (lifecycle) {
            destroyed = lifecycle.markDestroyed();
        }
        cleanupInstalledResources();
        if (!destroyed.preserveError()) {
            ServerState.publish(ServerSnapshot.stopped());
        }
        if (worker != null) {
            worker.shutdownNow();
        }
        super.onDestroy();
    }
}
