package com.pocketssh.app.nativeprocess;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resolves the packaged native runtime and creates a minimal PRoot view for SSH commands.
 *
 * <p>The selected raw shared folder is PRoot's rootfs, so guest {@code /} and SFTP
 * {@code /} name the same tree. Only a private {@code /bin}, a per-command {@code /tmp},
 * a small device-node allowlist, and individual applet aliases are bound into it. This class
 * never binds Android's {@code /system}, {@code /apex}, {@code /data}, or {@code /proc}.</p>
 *
 * <p>PRoot remains a compatibility layer running with the app UID, not a security boundary.</p>
 */
public final class NativeRuntime implements AutoCloseable {
    public static final int MAX_GLOBAL_NATIVE_PROCESSES = 4;
    public static final int MAX_NATIVE_PROCESSES_PER_USER = 2;
    public static final String PROOT_LIBRARY_NAME = "libpocketssh_proot.so";
    public static final String PROOT_LOADER_LIBRARY_NAME =
            "libpocketssh_proot_loader.so";
    public static final String BUSYBOX_LIBRARY_NAME = "libpocketssh_busybox.so";
    public static final String TOYBOX_LIBRARY_NAME = "libpocketssh_toybox.so";
    public static final String RSYNC_LIBRARY_NAME = "libpocketssh_rsync.so";
    public static final String EXEC_LIMITER_LIBRARY_NAME =
            "libpocketssh_exec_limiter.so";

    private static final int MAX_COMMAND_LENGTH = 16 * 1024;
    private static final int MAX_ARGUMENT_LENGTH = MAX_COMMAND_LENGTH;
    private static final String PROOT_DONT_POLLUTE_ROOTFS =
            "PROOT_DONT_POLLUTE_ROOTFS";
    private static final Object GLOBAL_ADMISSION_LOCK = new Object();
    private static final AtomicInteger GLOBAL_ACTIVE_NATIVE_PROCESSES = new AtomicInteger();
    private static final Map<String, AtomicInteger> GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER =
            new LinkedHashMap<>();

    private static final Set<String> TOYBOX_APPLETS = immutableSet(
            "base64", "basename", "cat", "chmod", "clear", "cmp", "cp", "cut", "date",
            "df", "diff", "dirname", "du", "echo", "env", "false", "file",
            "find", "grep", "gunzip", "gzip", "head", "ln", "ls", "md5sum",
            "mkdir", "mktemp", "mv", "od", "paste", "printenv", "printf", "pwd",
            "readlink", "realpath", "rm", "rmdir", "sed", "seq", "sha1sum",
            "sha256sum", "sleep", "sort", "stat", "tail", "tar", "tee", "test",
            "touch", "toybox", "tr", "true", "tty", "uname", "uniq", "wc", "which",
            "whoami", "xargs", "xxd", "yes");

    private static final Set<String> BUSYBOX_APPLETS = immutableSet(
            "sh", "vi", "vim", "less", "more", "awk", "expr", "stty",
            "bzip2", "bunzip2", "unzip");

    private static final List<String> DEVICE_BINDS = Collections.unmodifiableList(
            Arrays.asList(
                    "/dev/null",
                    "/dev/zero",
                    "/dev/random",
                    "/dev/urandom",
                    "/dev/tty"));

    private final File sharedRoot;
    private final File prootExecutable;
    private final File prootLoader;
    private final File busyboxExecutable;
    private final File toyboxExecutable;
    private final File rsyncExecutable;
    private final File execLimiterExecutable;
    private final Path runtimeRoot;
    private final Path sessionRoot;
    private final Map<String, File> appletExecutables;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public NativeRuntime(Context context, Path selectedRawSharedRoot) throws IOException {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(selectedRawSharedRoot, "selectedRawSharedRoot");

        sharedRoot = requireSharedRoot(selectedRawSharedRoot);
        ApplicationInfo applicationInfo = context.getApplicationContext().getApplicationInfo();
        File nativeDirectory = new File(
                Objects.requireNonNull(applicationInfo.nativeLibraryDir, "nativeLibraryDir"))
                .getCanonicalFile();
        prootExecutable = requirePackagedFile(
                nativeDirectory, PROOT_LIBRARY_NAME, true);
        prootLoader = requirePackagedFile(
                nativeDirectory, PROOT_LOADER_LIBRARY_NAME, false);
        busyboxExecutable = requirePackagedFile(
                nativeDirectory, BUSYBOX_LIBRARY_NAME, true);
        toyboxExecutable = requirePackagedFile(
                nativeDirectory, TOYBOX_LIBRARY_NAME, true);
        rsyncExecutable = requirePackagedFile(
                nativeDirectory, RSYNC_LIBRARY_NAME, true);
        execLimiterExecutable = requirePackagedFile(
                nativeDirectory, EXEC_LIMITER_LIBRARY_NAME, true);

        Path base = context.getApplicationContext().getCacheDir().toPath()
                .resolve("pocketssh-native-runtime");
        Files.createDirectories(base);
        Path newRuntimeRoot = Files.createTempDirectory(base, "server-");
        boolean initialized = false;
        try {
            runtimeRoot = newRuntimeRoot;
            sessionRoot = Files.createDirectory(runtimeRoot.resolve("sessions"));
            appletExecutables = createAppletMap();
            initialized = true;
        } finally {
            if (!initialized) {
                deleteTreeQuietly(newRuntimeRoot);
            }
        }
    }

    /** Opens one command-scoped runtime with its own private guest {@code /tmp}. */
    public Session openSession(String username) throws IOException {
        String checkedUsername = requireUsername(username);
        if (closed.get()) {
            throw new IOException("native runtime is closed");
        }
        Path sessionDirectory = Files.createTempDirectory(sessionRoot, "session-");
        Session session;
        try {
            Path privateBinDirectory = Files.createDirectory(
                    sessionDirectory.resolve("bin"));
            createAppletPlaceholders(privateBinDirectory);
            Path guestTemporaryDirectory = Files.createDirectory(
                    sessionDirectory.resolve("guest-tmp"));
            Path prootTemporaryDirectory = Files.createDirectory(
                    sessionDirectory.resolve("proot-tmp"));
            session = new Session(
                    checkedUsername,
                    sessionDirectory,
                    privateBinDirectory,
                    guestTemporaryDirectory,
                    prootTemporaryDirectory);
        } catch (IOException | RuntimeException exception) {
            deleteTreeQuietly(sessionDirectory);
            throw exception;
        }
        sessions.add(session);
        if (closed.get()) {
            session.close();
            throw new IOException("native runtime is closed");
        }
        return session;
    }

    /** Returns the applet names exposed as individual files under guest {@code /bin}. */
    public Set<String> exposedApplets() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(appletExecutables.keySet()));
    }

    /** Visible for status reporting and deterministic admission tests. */
    public int activeNativeProcessCount() {
        return GLOBAL_ACTIVE_NATIVE_PROCESSES.get();
    }

    /** Visible for status reporting and deterministic admission tests. */
    public int activeNativeProcessCount(String username) {
        synchronized (GLOBAL_ADMISSION_LOCK) {
            AtomicInteger count = GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER.get(
                    requireUsername(username));
            return count == null ? 0 : count.get();
        }
    }

    /** Builds the standard guest-shell command used for an SSH exec request. */
    public List<String> resolveExecCommand(String rawCommand) {
        return buildExecShellCommandForTest(rawCommand);
    }

    static List<String> buildExecShellCommandForTest(String rawCommand) {
        Objects.requireNonNull(rawCommand, "rawCommand");
        if (rawCommand.length() > MAX_COMMAND_LENGTH) {
            throw new IllegalArgumentException("command is too long");
        }
        for (int index = 0; index < rawCommand.length(); index++) {
            if (rawCommand.charAt(index) == '\0') {
                throw new IllegalArgumentException("command contains NUL");
            }
        }
        return Collections.unmodifiableList(Arrays.asList("/bin/sh", "-c", rawCommand));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && sessions.isEmpty()) {
            deleteTreeQuietly(runtimeRoot);
        }
    }

    public final class Session implements AutoCloseable {
        private final String username;
        private final Path sessionDirectory;
        private final Path privateBinDirectory;
        private final Path guestTemporaryDirectory;
        private final Path prootTemporaryDirectory;
        private final AtomicBoolean sessionClosed = new AtomicBoolean();
        private final AtomicBoolean processStartClaimed = new AtomicBoolean();
        private final AtomicBoolean admissionHeld = new AtomicBoolean();

        private Session(
                String username,
                Path sessionDirectory,
                Path privateBinDirectory,
                Path guestTemporaryDirectory,
                Path prootTemporaryDirectory) {
            this.username = username;
            this.sessionDirectory = sessionDirectory;
            this.privateBinDirectory = privateBinDirectory;
            this.guestTemporaryDirectory = guestTemporaryDirectory;
            this.prootTemporaryDirectory = prootTemporaryDirectory;
        }

        /** Starts one direct argv command under the real native PTY. */
        public NativePtyProcess startPty(
                List<String> guestCommand,
                String terminalName,
                int rows,
                int columns) throws IOException {
            return startPty(
                    guestCommand,
                    terminalName,
                    rows,
                    columns,
                    NativePtyProcess.DEFAULT_OUTPUT_MODE_FLAGS);
        }

        NativePtyProcess startPty(
                List<String> guestCommand,
                String terminalName,
                int rows,
                int columns,
                int outputModeFlags) throws IOException {
            requireOpen();
            claimAdmission();
            boolean started = false;
            try {
                List<String> arguments = buildProotArguments(guestCommand);
                Map<String, String> environment = buildEnvironment(terminalName, true);
                NativePtyProcess process = NativePtyProcess.start(
                        arguments.toArray(new String[0]),
                        environmentArray(environment),
                        sharedRoot.getAbsolutePath(),
                        rows,
                        columns,
                        outputModeFlags);
                started = true;
                return process;
            } finally {
                if (!started) {
                    releaseAdmission();
                }
            }
        }

        /** Starts one direct argv command with ordinary stdin/stdout/stderr pipes. */
        public Process startPiped(
                List<String> guestCommand,
                String terminalName,
                boolean mergeErrorStream)
                throws IOException {
            requireOpen();
            claimAdmission();
            boolean started = false;
            try {
                List<String> arguments = new ArrayList<>();
                arguments.add(execLimiterExecutable.getAbsolutePath());
                arguments.addAll(buildProotArguments(guestCommand));
                ProcessBuilder builder = new ProcessBuilder(arguments);
                builder.directory(sharedRoot);
                builder.redirectErrorStream(mergeErrorStream);
                Map<String, String> processEnvironment = builder.environment();
                processEnvironment.clear();
                processEnvironment.putAll(buildEnvironment(terminalName, false));
                Process process = builder.start();
                started = true;
                return process;
            } finally {
                if (!started) {
                    releaseAdmission();
                }
            }
        }

        public List<String> interactiveShellCommand() {
            return Collections.unmodifiableList(Arrays.asList("/bin/sh", "-i"));
        }

        @Override
        public void close() {
            if (!sessionClosed.compareAndSet(false, true)) {
                return;
            }
            releaseAdmission();
            deleteTreeQuietly(sessionDirectory);
            sessions.remove(this);
            if (closed.get() && sessions.isEmpty()) {
                deleteTreeQuietly(runtimeRoot);
            }
        }

        private void requireOpen() throws IOException {
            if (sessionClosed.get()) {
                throw new IOException("native runtime session is closed");
            }
        }

        private void claimAdmission() throws IOException {
            if (!processStartClaimed.compareAndSet(false, true)) {
                throw new IOException("this native runtime session already started a process");
            }
            synchronized (GLOBAL_ADMISSION_LOCK) {
                AtomicInteger userCount = GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER.get(username);
                int currentUserCount = userCount == null ? 0 : userCount.get();
                if (GLOBAL_ACTIVE_NATIVE_PROCESSES.get() >= MAX_GLOBAL_NATIVE_PROCESSES
                        || currentUserCount >= MAX_NATIVE_PROCESSES_PER_USER) {
                    throw new BusyException(
                            "server busy: native process limit reached (4 total, 2 per user)");
                }
                if (userCount == null) {
                    userCount = new AtomicInteger();
                    GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER.put(username, userCount);
                }
                GLOBAL_ACTIVE_NATIVE_PROCESSES.incrementAndGet();
                userCount.incrementAndGet();
                admissionHeld.set(true);
            }
        }

        private void releaseAdmission() {
            if (!admissionHeld.compareAndSet(true, false)) {
                return;
            }
            synchronized (GLOBAL_ADMISSION_LOCK) {
                int globalCount = GLOBAL_ACTIVE_NATIVE_PROCESSES.decrementAndGet();
                AtomicInteger userCount = GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER.get(username);
                if (userCount != null && userCount.decrementAndGet() == 0) {
                    GLOBAL_ACTIVE_NATIVE_PROCESSES_BY_USER.remove(username);
                }
                if (globalCount < 0) {
                    GLOBAL_ACTIVE_NATIVE_PROCESSES.set(0);
                    throw new IllegalStateException("native process admission underflow");
                }
            }
        }

        private List<String> buildProotArguments(List<String> guestCommand) {
            Objects.requireNonNull(guestCommand, "guestCommand");
            if (guestCommand.isEmpty()) {
                throw new IllegalArgumentException("guest command must not be empty");
            }

            List<String> arguments = new ArrayList<>();
            arguments.add(prootExecutable.getAbsolutePath());
            arguments.add("--kill-on-exit");
            arguments.add("--rootfs=" + sharedRoot.getAbsolutePath());
            arguments.add("--cwd=/");
            addBind(arguments, privateBinDirectory.toFile(), "/bin");
            for (Map.Entry<String, File> entry : appletExecutables.entrySet()) {
                addBind(arguments, entry.getValue(), "/bin/" + entry.getKey());
            }
            addBind(arguments, guestTemporaryDirectory.toFile(), "/tmp");
            for (String devicePath : DEVICE_BINDS) {
                addBind(arguments, new File(devicePath), devicePath);
            }
            for (String argument : guestCommand) {
                requireArgument(argument);
                arguments.add(argument);
            }
            return arguments;
        }

        private Map<String, String> buildEnvironment(String terminalName, boolean hasPty) {
            return buildCommandEnvironment(
                    username,
                    terminalName,
                    hasPty,
                    prootLoader.getAbsolutePath(),
                    prootTemporaryDirectory.toAbsolutePath().toString());
        }
    }

    static Map<String, String> buildCommandEnvironment(
            String username,
            String terminalName,
            boolean hasPty,
            String prootLoaderPath,
            String prootTemporaryPath) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("HOME", "/");
        environment.put("USER", username);
        environment.put("LOGNAME", username);
        environment.put("SHELL", "/bin/sh");
        environment.put("PATH", "/bin");
        environment.put("PWD", "/");
        environment.put("TMPDIR", "/tmp");
        environment.put("HISTFILE", "/tmp/.ash_history");
        environment.put("LANG", "C.UTF-8");
        environment.put("LC_ALL", "C.UTF-8");
        environment.put("TERM", sanitizeTerminalName(terminalName, hasPty));
        environment.put("PS1", username + "@pocketssh:\\w\\$ ");
        environment.put("PROOT_LOADER", prootLoaderPath);
        environment.put("PROOT_TMP_DIR", prootTemporaryPath);
        // PRoot normally creates missing bind-target placeholders in its rootfs. Here the
        // rootfs is the user's shared folder, so keep that glue in PROOT_TMP_DIR instead.
        environment.put(PROOT_DONT_POLLUTE_ROOTFS, "1");
        return environment;
    }

    private Map<String, File> createAppletMap() {
        Map<String, File> result = new TreeMap<>();
        for (String applet : TOYBOX_APPLETS) {
            result.put(applet, toyboxExecutable);
        }
        for (String applet : BUSYBOX_APPLETS) {
            result.put(applet, busyboxExecutable);
        }
        result.put("rsync", rsyncExecutable);
        return Collections.unmodifiableMap(result);
    }

    private void createAppletPlaceholders(Path privateBinDirectory) throws IOException {
        for (String applet : appletExecutables.keySet()) {
            Path placeholder = privateBinDirectory.resolve(applet).normalize();
            if (!privateBinDirectory.equals(placeholder.getParent())) {
                throw new IOException("invalid packaged applet name: " + applet);
            }
            Files.createFile(placeholder);
        }
    }

    private static File requireSharedRoot(Path path) throws IOException {
        File root = path.toFile().getCanonicalFile();
        if (!root.isDirectory() || !root.canRead() || !root.canWrite()) {
            throw new IOException("selected shared folder is not readable and writable");
        }
        return root;
    }

    private static File requirePackagedFile(
            File nativeDirectory, String name, boolean requireExecutable) throws IOException {
        File file = new File(nativeDirectory, name).getCanonicalFile();
        if (!nativeDirectory.equals(file.getParentFile()) || !file.isFile() || !file.canRead()
                || (requireExecutable && !file.canExecute())) {
            throw new IOException("required packaged native file is unavailable: " + name);
        }
        return file;
    }

    private static void addBind(List<String> arguments, File host, String guest) {
        String hostPath = host.getAbsolutePath();
        if (hostPath.indexOf(':') >= 0 || guest.indexOf(':') >= 0) {
            throw new IllegalArgumentException("PRoot bind paths containing ':' are unsupported");
        }
        arguments.add("--bind=" + hostPath + ":" + guest);
    }

    private static String[] environmentArray(Map<String, String> environment) {
        String[] result = new String[environment.size()];
        int index = 0;
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            result[index++] = entry.getKey() + "=" + entry.getValue();
        }
        return result;
    }

    private static String sanitizeTerminalName(String value, boolean hasPty) {
        String fallback = hasPty ? "xterm-256color" : "dumb";
        if (value == null || value.isEmpty() || value.length() > 64) {
            return fallback;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            boolean accepted = (character >= 'A' && character <= 'Z')
                    || (character >= 'a' && character <= 'z')
                    || (character >= '0' && character <= '9')
                    || character == '+' || character == '-' || character == '.'
                    || character == '_';
            if (!accepted) {
                return fallback;
            }
        }
        return value;
    }

    private static String requireUsername(String username) {
        Objects.requireNonNull(username, "username");
        if (!username.matches("[a-z][a-z0-9_-]*")) {
            throw new IllegalArgumentException("invalid app-managed username");
        }
        return username;
    }

    private static void requireArgument(String argument) {
        Objects.requireNonNull(argument, "command argument");
        if (argument.length() > MAX_ARGUMENT_LENGTH || argument.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("invalid command argument");
        }
    }

    private static Set<String> immutableSet(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(values)));
    }

    private static void deleteTreeQuietly(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                        throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.deleteIfExists(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Cache cleanup is best effort and must not mask command shutdown.
        }
    }

    /** A retryable rejection caused by the native process admission caps. */
    public static final class BusyException extends IOException {
        private BusyException(String message) {
            super(message);
        }
    }
}
