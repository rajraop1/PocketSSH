package com.pocketssh.app.server;

import android.content.Context;

import com.pocketssh.app.accounts.UserStore;
import com.pocketssh.app.monitor.TrafficMonitor;
import com.pocketssh.app.nativeprocess.NativeRuntime;
import com.pocketssh.app.nativeprocess.NativeSshCommand;
import com.pocketssh.app.storage.FolderAccessManager;

import org.apache.sshd.common.AttributeRepository;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionContext;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Owns one start-to-stop Apache MINA SSHD instance. Instances are not reusable. */
public final class PocketSshServer implements AutoCloseable {
    private static final int MAX_SESSIONS_PER_USER = 4;
    private static final int MAX_CHANNELS_PER_SESSION = 16;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final AttributeRepository.AttributeKey<UserStore.AuthenticationTicket>
            AUTHENTICATION_TICKET = new AttributeRepository.AttributeKey<>();
    private static final AttributeRepository.AttributeKey<SessionResources>
            SESSION_RESOURCES = new AttributeRepository.AttributeKey<>();
    private final Context context;
    private final String host;
    private final int port;
    private final Path startupSharedRoot;
    private final UserStore users;
    private final TrafficMonitor trafficMonitor;
    private final boolean allowSshTunneling;
    private final Set<Long> authenticatedSessions = ConcurrentHashMap.newKeySet();
    private final Set<SessionResources> activeSessionResources =
            ConcurrentHashMap.newKeySet();

    private SshServer server;

    public PocketSshServer(
            Context context,
            String host,
            int port,
            Path startupSharedRoot,
            UserStore users,
            TrafficMonitor trafficMonitor,
            boolean allowSshTunneling) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.port = port;
        this.startupSharedRoot = startupSharedRoot.toAbsolutePath().normalize();
        this.users = users;
        this.trafficMonitor = trafficMonitor;
        this.allowSshTunneling = allowSshTunneling;
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            throw new IllegalStateException("This SSH server instance was already used");
        }
        try (NativeRuntime ignored = new NativeRuntime(context, startupSharedRoot)) {
            // Validate packaged native tools and the initial folder before reporting RUNNING.
        }
        SshServer candidate = null;
        try {
            candidate = SshServer.setUpDefaultServer();
            candidate.setIoServiceFactoryFactory(new Nio2ServiceFactoryFactory());
            candidate.setHost(host);
            candidate.setPort(port);
            CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(
                    candidate, MAX_SESSIONS_PER_USER);
            CoreModuleProperties.MAX_CONCURRENT_CHANNELS.set(
                    candidate, MAX_CHANNELS_PER_SESSION);
            CoreModuleProperties.CHANNEL_OPEN_TIMEOUT.set(candidate, REQUEST_TIMEOUT);
            CoreModuleProperties.FORWARD_REQUEST_TIMEOUT.set(candidate, REQUEST_TIMEOUT);
            CoreModuleProperties.IO_CONNECT_TIMEOUT.set(candidate, REQUEST_TIMEOUT);
            candidate.setForwardingFilter(allowSshTunneling
                    ? DirectTcpipForwardingFilter.INSTANCE
                    : RejectAllForwardingFilter.INSTANCE);
            RemoteForwardLimitListener remoteForwardLimits =
                    new RemoteForwardLimitListener();
            candidate.addPortForwardingEventListener(remoteForwardLimits);

            Path hostKeyFile = context.getFilesDir().toPath().resolve("ssh_host_rsa.key");
            SimpleGeneratorHostKeyProvider hostKeys =
                    new SimpleGeneratorHostKeyProvider(hostKeyFile);
            hostKeys.setAlgorithm(KeyUtils.RSA_ALGORITHM);
            hostKeys.setKeySize(3072);
            candidate.setKeyPairProvider(hostKeys);

            candidate.setPasswordAuthenticator((username, password, session) ->
                    recordAuthenticationTicket(
                            session,
                            users.authenticatePasswordWithTicket(username, password)));
            candidate.setPublickeyAuthenticator((username, key, session) ->
                    recordAuthenticationTicket(
                            session,
                            users.authenticatePublicKeyWithTicket(username, key)));

            VirtualFileSystemFactory fileSystems = new VirtualFileSystemFactory() {
                @Override
                public Path getUserHomeDir(SessionContext session) throws IOException {
                    return requireSessionResources(session).sharedRoot();
                }
            };
            candidate.setFileSystemFactory(fileSystems);
            candidate.setSubsystemFactories(Collections.singletonList(
                    new SftpSubsystemFactory.Builder().build()));
            candidate.setShellFactory(channel -> NativeSshCommand.shell(
                    requireSessionResources(channel.getSession()).nativeRuntime()));
            candidate.setCommandFactory(
                    (channel, command) -> NativeSshCommand.exec(
                            requireSessionResources(channel.getSession()).nativeRuntime(),
                            command));
            candidate.addSessionListener(new SessionListener() {
                @Override
                public void sessionEvent(Session session, Event event) {
                    if (event == Event.Authenticated) {
                        UserStore.AuthenticationTicket ticket =
                                session.removeAttribute(AUTHENTICATION_TICKET);
                        if (!users.isAuthenticationTicketCurrent(
                                ticket, session.getUsername())) {
                            throw new IllegalStateException(
                                    "Account authorization changed before the SSH session started");
                        }
                        try {
                            installSessionResources(session);
                        } catch (IOException exception) {
                            throw new IllegalStateException(
                                    "The selected session folder is unavailable", exception);
                        }
                        authenticatedSessions.add(session.getIoSession().getId());
                        publishSessionCount();
                    }
                }

                @Override
                public void sessionClosed(Session session) {
                    remoteForwardLimits.sessionClosed(session);
                    authenticatedSessions.remove(session.getIoSession().getId());
                    publishSessionCount();
                }
            });

            candidate.start();
            server = candidate;
        } catch (IOException | RuntimeException exception) {
            if (candidate != null) {
                try {
                    candidate.stop(true);
                } catch (Exception ignored) {
                    // Preserve the original startup failure.
                }
            }
            throw exception;
        }
    }

    public synchronized boolean isRunning() {
        return server != null && server.isStarted();
    }

    private static boolean recordAuthenticationTicket(
            SessionContext session, UserStore.AuthenticationTicket ticket) {
        if (ticket == null) {
            session.removeAttribute(AUTHENTICATION_TICKET);
            return false;
        }
        session.setAttribute(AUTHENTICATION_TICKET, ticket);
        return true;
    }

    @Override
    public synchronized void close() {
        SshServer current = server;
        server = null;
        authenticatedSessions.clear();
        publishSessionCount();
        if (current != null) {
            try {
                current.stop(true);
            } catch (IOException ignored) {
                // Service shutdown continues; a new start creates a new server instance.
            }
        }
        for (SessionResources resources
                : activeSessionResources.toArray(new SessionResources[0])) {
            resources.close();
        }
        activeSessionResources.clear();
    }

    private void installSessionResources(Session session) throws IOException {
        FolderAccessManager.FolderLease folderLease = null;
        SessionResources resources = null;
        try {
            folderLease = FolderAccessManager.acquireSelectedFolder(context);
            resources = new SessionResources(folderLease);
            folderLease = null;
            synchronized (session) {
                if (session.getAttribute(SESSION_RESOURCES) != null) {
                    throw new IOException("SSH session folder was already initialized");
                }
                session.setAttribute(SESSION_RESOURCES, resources);
            }
            activeSessionResources.add(resources);
            SessionResources installed = resources;
            session.addCloseFutureListener(ignored -> closeSessionResources(session, installed));
            resources = null;
        } catch (FolderAccessManager.SelectionException exception) {
            throw new IOException(exception.getMessage(), exception);
        } finally {
            if (resources != null) {
                resources.close();
            }
            if (folderLease != null) {
                folderLease.close();
            }
        }
    }

    private SessionResources requireSessionResources(SessionContext session) throws IOException {
        SessionResources resources = session.getAttribute(SESSION_RESOURCES);
        if (!session.isAuthenticated() || resources == null) {
            throw new NoSuchFileException("No authenticated session folder");
        }
        return resources;
    }

    private void closeSessionResources(Session session, SessionResources resources) {
        synchronized (session) {
            if (session.getAttribute(SESSION_RESOURCES) == resources) {
                session.removeAttribute(SESSION_RESOURCES);
            }
        }
        activeSessionResources.remove(resources);
        resources.close();
    }

    private void publishSessionCount() {
        int count = authenticatedSessions.size();
        trafficMonitor.setActiveSessions(count);
        ServerSnapshot previous = ServerState.get();
        ServerState.publish(previous.withActiveSessions(count));
    }

    private final class SessionResources implements AutoCloseable {
        private final FolderAccessManager.FolderLease folderLease;
        private NativeRuntime nativeRuntime;
        private boolean closed;

        private SessionResources(FolderAccessManager.FolderLease folderLease) throws IOException {
            this.folderLease = folderLease;
            nativeRuntime = new NativeRuntime(context, sharedRoot());
        }

        private Path sharedRoot() throws IOException {
            synchronized (this) {
                if (closed) {
                    throw new IOException("SSH session resources are closed");
                }
                return folderLease.getRootDirectory().toPath().toAbsolutePath().normalize();
            }
        }

        private NativeRuntime nativeRuntime() throws IOException {
            synchronized (this) {
                if (closed) {
                    throw new IOException("SSH session resources are closed");
                }
                if (nativeRuntime == null) {
                    throw new IOException("SSH session native runtime is closed");
                }
                return nativeRuntime;
            }
        }

        @Override
        public void close() {
            NativeRuntime currentRuntime;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                currentRuntime = nativeRuntime;
                nativeRuntime = null;
            }
            if (currentRuntime != null) {
                currentRuntime.close();
            }
            folderLease.close();
        }
    }
}
