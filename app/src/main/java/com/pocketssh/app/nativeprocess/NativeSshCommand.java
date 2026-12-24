package com.pocketssh.app.nativeprocess;

import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.SignalListener;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Apache MINA command adapter for the minimal native PRoot runtime. */
public final class NativeSshCommand implements Command {
    private static final int DEFAULT_ROWS = 24;
    private static final int DEFAULT_COLUMNS = 80;
    private static final int MAX_TERMINAL_SIZE = 65_535;
    private static final int STATUS_FAILURE = 1;
    private static final int STATUS_INTERRUPTED = 130;
    private static final int STATUS_TERMINATED = 143;
    private static final int STATUS_NOT_FOUND = 127;
    private static final int STATUS_TEMPORARY_FAILURE = 75;
    // A zero Thread.join timeout waits until EOF, preventing large command output truncation.
    private static final long OUTPUT_DRAIN_MILLIS = 0;
    private static final long PUMP_JOIN_MILLIS = 500;
    private static final long PROCESS_TERM_MILLIS = 300;
    private static final long PROCESS_KILL_MILLIS = 500;

    private static final Collection<Signal> FORWARDED_SIGNALS = EnumSet.of(
            Signal.HUP,
            Signal.INT,
            Signal.QUIT,
            Signal.KILL,
            Signal.TERM,
            Signal.CONT,
            Signal.STOP,
            Signal.WINCH);

    private final NativeRuntime runtime;
    private final String rawCommand;
    private final boolean shellRequest;
    private final AtomicBoolean callbackSent = new AtomicBoolean();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicReference<IOException> pumpFailure = new AtomicReference<>();
    private final CopyOnWriteArrayList<Thread> pumpThreads = new CopyOnWriteArrayList<>();

    private volatile InputStream inputStream;
    private volatile OutputStream outputStream;
    private volatile OutputStream errorStream;
    private volatile ExitCallback exitCallback;
    private volatile Thread worker;
    private volatile NativeRuntime.Session runtimeSession;
    private volatile NativePtyProcess nativeProcess;
    private volatile Process pipedProcess;
    private volatile Environment commandEnvironment;
    private volatile SignalListener signalListener;

    /** Creates a shell command. Intended for use from MINA's ShellFactory. */
    public static NativeSshCommand shell(NativeRuntime runtime) {
        return new NativeSshCommand(runtime, null, true);
    }

    /** Creates an exec command. Intended for use from MINA's CommandFactory. */
    public static NativeSshCommand exec(NativeRuntime runtime, String rawCommand) {
        return new NativeSshCommand(runtime, rawCommand, false);
    }

    public NativeSshCommand(NativeRuntime runtime, String rawCommand, boolean shellRequest) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.rawCommand = rawCommand;
        this.shellRequest = shellRequest;
        if (shellRequest && rawCommand != null) {
            throw new IllegalArgumentException("a shell request must not contain an exec command");
        }
        if (!shellRequest && rawCommand == null) {
            throw new IllegalArgumentException("an exec request requires a command");
        }
    }

    @Override
    public void setInputStream(InputStream inputStream) {
        this.inputStream = inputStream;
    }

    @Override
    public void setOutputStream(OutputStream outputStream) {
        this.outputStream = outputStream;
    }

    @Override
    public void setErrorStream(OutputStream errorStream) {
        this.errorStream = errorStream;
    }

    @Override
    public void setExitCallback(ExitCallback exitCallback) {
        this.exitCallback = exitCallback;
    }

    @Override
    public synchronized void start(ChannelSession channel, Environment environment)
            throws IOException {
        if (worker != null) {
            throw new IOException("command was already started");
        }
        if (inputStream == null || outputStream == null || exitCallback == null) {
            throw new IOException("command streams or exit callback were not initialized");
        }
        Objects.requireNonNull(channel, "channel");
        commandEnvironment = Objects.requireNonNull(environment, "environment");

        SignalListener listener = (ignored, signal) -> handleSignal(signal);
        signalListener = listener;
        environment.addSignalListener(listener, FORWARDED_SIGNALS);

        String username = channel.getSession().getUsername();
        Thread commandThread = new Thread(
                () -> runCommand(username, environment),
                shellRequest ? "pocketssh-native-shell" : "pocketssh-native-exec");
        commandThread.setDaemon(true);
        worker = commandThread;
        commandThread.start();
    }

    @Override
    public void destroy(ChannelSession channel) {
        stopping.set(true);
        removeSignalListener();
        closeQuietly(inputStream);
        terminateActiveProcess();
        interruptPumps();
        Thread commandThread = worker;
        if (commandThread != null) {
            commandThread.interrupt();
        }
    }

    private void runCommand(String username, Environment environment) {
        int status = STATUS_FAILURE;
        try {
            NativeRuntime.Session session = runtime.openSession(username);
            runtimeSession = session;
            List<String> command = shellRequest
                    ? session.interactiveShellCommand()
                    : runtime.resolveExecCommand(rawCommand);
            if (stopping.get()) {
                status = STATUS_TERMINATED;
            } else if (hasPty(environment)) {
                status = runWithPty(session, command, environment);
            } else {
                status = runWithPipes(session, command, environment);
            }
        } catch (NativeRuntime.BusyException exception) {
            status = STATUS_TEMPORARY_FAILURE;
            writeFailure(exception.getMessage(), hasPty(environment));
        } catch (IllegalArgumentException exception) {
            status = STATUS_NOT_FOUND;
            writeFailure(exception.getMessage(), hasPty(environment));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            status = stopping.get() ? STATUS_TERMINATED : STATUS_INTERRUPTED;
        } catch (IOException exception) {
            if (!stopping.get()) {
                writeFailure(safeMessage(exception), hasPty(environment));
            }
            status = stopping.get() ? STATUS_TERMINATED : STATUS_FAILURE;
        } finally {
            stopping.set(true);
            removeSignalListener();
            terminateActiveProcess();
            closeQuietly(inputStream);
            interruptPumps();
            joinAllPumps(PUMP_JOIN_MILLIS);
            NativeRuntime.Session session = runtimeSession;
            runtimeSession = null;
            if (session != null) {
                session.close();
            }
            worker = null;
            notifyExit(status);
        }
    }

    private int runWithPty(
            NativeRuntime.Session session,
            List<String> command,
            Environment environment) throws IOException, InterruptedException {
        int rows = terminalDimension(environment, Environment.ENV_LINES, DEFAULT_ROWS);
        int columns = terminalDimension(
                environment, Environment.ENV_COLUMNS, DEFAULT_COLUMNS);
        String terminalName = environmentValue(environment, Environment.ENV_TERM);
        int outputModeFlags = terminalOutputModeFlags(environment.getPtyModes());

        NativePtyProcess process = session.startPty(
                command, terminalName, rows, columns, outputModeFlags);
        nativeProcess = process;
        if (stopping.get()) {
            return STATUS_TERMINATED;
        }

        Thread inputPump = startPump("pocketssh-ssh-to-pty", () -> {
            copy(inputStream, process.getOutputStream());
            if (!stopping.get()) {
                process.getOutputStream().write(4);
                process.getOutputStream().flush();
            }
        });
        Thread outputPump = startPump("pocketssh-pty-to-ssh", () ->
                copy(process.getInputStream(), outputStream));

        int status;
        try {
            status = process.waitFor();
        } catch (IOException exception) {
            if (stopping.get()) {
                status = STATUS_TERMINATED;
            } else {
                throw exception;
            }
        }

        joinPump(outputPump, OUTPUT_DRAIN_MILLIS);
        stopping.set(true);
        process.close();
        nativeProcess = null;
        closeQuietly(inputStream);
        inputPump.interrupt();
        joinPump(inputPump, PUMP_JOIN_MILLIS);
        IOException failure = pumpFailure.get();
        return failure != null && status == 0 ? STATUS_FAILURE : status;
    }

    private int runWithPipes(
            NativeRuntime.Session session,
            List<String> command,
            Environment environment) throws IOException, InterruptedException {
        String terminalName = environmentValue(environment, Environment.ENV_TERM);
        boolean mergeErrorStream = errorStream == null;
        Process process = session.startPiped(command, terminalName, mergeErrorStream);
        pipedProcess = process;
        if (stopping.get()) {
            return STATUS_TERMINATED;
        }

        Thread inputPump = startPump("pocketssh-ssh-to-process", () -> {
            try (OutputStream processInput = process.getOutputStream()) {
                copy(inputStream, processInput);
            }
        });
        Thread outputPump = startPump("pocketssh-process-to-ssh", () ->
                copy(process.getInputStream(), outputStream));
        Thread errorPump = mergeErrorStream ? null : startPump(
                "pocketssh-process-errors-to-ssh",
                () -> copy(process.getErrorStream(), errorStream));

        int status = process.waitFor();
        joinPump(outputPump, OUTPUT_DRAIN_MILLIS);
        joinPump(errorPump, OUTPUT_DRAIN_MILLIS);
        stopping.set(true);
        closeQuietly(process.getOutputStream());
        closeQuietly(inputStream);
        inputPump.interrupt();
        joinPump(inputPump, PUMP_JOIN_MILLIS);
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
        pipedProcess = null;
        IOException failure = pumpFailure.get();
        return failure != null && status == 0 ? STATUS_FAILURE : status;
    }

    private Thread startPump(String name, IoTask task) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (IOException exception) {
                if (!stopping.get() && activeProcessIsAlive()
                        && pumpFailure.compareAndSet(null, exception)) {
                    terminateActiveProcess();
                }
            }
        }, name);
        thread.setDaemon(true);
        pumpThreads.add(thread);
        thread.start();
        return thread;
    }

    private static void copy(InputStream source, OutputStream destination) throws IOException {
        byte[] buffer = new byte[8192];
        int count;
        while ((count = source.read(buffer)) >= 0) {
            if (count == 0) {
                continue;
            }
            destination.write(buffer, 0, count);
            destination.flush();
        }
    }

    private void handleSignal(Signal signal) {
        if (signal == null || stopping.get()) {
            return;
        }
        NativePtyProcess pty = nativeProcess;
        if (pty != null) {
            try {
                if (signal == Signal.WINCH) {
                    Environment environment = commandEnvironment;
                    pty.resize(
                            terminalDimension(environment, Environment.ENV_LINES, DEFAULT_ROWS),
                            terminalDimension(
                                    environment,
                                    Environment.ENV_COLUMNS,
                                    DEFAULT_COLUMNS));
                    return;
                }
                NativePtyProcess.Signal nativeSignal = nativeSignal(signal);
                if (nativeSignal != null) {
                    pty.sendSignal(nativeSignal);
                }
            } catch (IOException ignored) {
                // Signal delivery may race normal process exit.
            }
            return;
        }

        Process process = pipedProcess;
        if (process != null && signal != Signal.WINCH) {
            if (signal == Signal.KILL) {
                process.destroyForcibly();
            } else if (signal == Signal.HUP
                    || signal == Signal.INT
                    || signal == Signal.QUIT
                    || signal == Signal.TERM) {
                // Android's minSdk-26 Process API exposes no child PID. Process.destroy()
                // is the only supported direct signal path for a pipe-backed command.
                process.destroy();
            }
        }
    }

    private static NativePtyProcess.Signal nativeSignal(Signal signal) {
        if (signal == Signal.HUP) {
            return NativePtyProcess.Signal.HANGUP;
        }
        if (signal == Signal.INT) {
            return NativePtyProcess.Signal.INTERRUPT;
        }
        if (signal == Signal.QUIT) {
            return NativePtyProcess.Signal.QUIT;
        }
        if (signal == Signal.KILL) {
            return NativePtyProcess.Signal.KILL;
        }
        if (signal == Signal.TERM) {
            return NativePtyProcess.Signal.TERMINATE;
        }
        if (signal == Signal.STOP) {
            return NativePtyProcess.Signal.STOP;
        }
        if (signal == Signal.CONT) {
            return NativePtyProcess.Signal.CONTINUE;
        }
        return null;
    }

    private boolean activeProcessIsAlive() {
        NativePtyProcess pty = nativeProcess;
        if (pty != null) {
            try {
                return pty.isAlive();
            } catch (IOException ignored) {
                return false;
            }
        }
        Process process = pipedProcess;
        return process != null && process.isAlive();
    }

    private void terminateActiveProcess() {
        NativePtyProcess pty = nativeProcess;
        if (pty != null) {
            pty.close();
        }

        Process process = pipedProcess;
        if (process != null) {
            closeQuietly(process.getOutputStream());
            process.destroy();
            try {
                if (!process.waitFor(PROCESS_TERM_MILLIS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(PROCESS_KILL_MILLIS, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
        }
    }

    private void removeSignalListener() {
        Environment environment = commandEnvironment;
        SignalListener listener = signalListener;
        signalListener = null;
        if (environment != null && listener != null) {
            environment.removeSignalListener(listener);
        }
    }

    private void interruptPumps() {
        for (Thread thread : pumpThreads) {
            thread.interrupt();
        }
    }

    private void joinAllPumps(long timeoutMillis) {
        for (Thread thread : pumpThreads) {
            try {
                joinPump(thread, timeoutMillis);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        pumpThreads.clear();
    }

    private static void joinPump(Thread thread, long timeoutMillis)
            throws InterruptedException {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        thread.join(timeoutMillis);
        if (thread.isAlive()) {
            thread.interrupt();
        }
    }

    private static boolean hasPty(Environment environment) {
        return environment != null
                && environment.getEnv() != null
                && environment.getEnv().containsKey(Environment.ENV_TERM);
    }

    private static int terminalDimension(
            Environment environment, String name, int fallback) {
        String value = environmentValue(environment, name);
        if (value == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed >= 1 && parsed <= MAX_TERMINAL_SIZE ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String environmentValue(Environment environment, String name) {
        Map<String, String> values = environment == null ? null : environment.getEnv();
        return values == null ? null : values.get(name);
    }

    static int terminalOutputModeFlags(Map<PtyMode, Integer> modes) {
        int flags = 0;
        if (booleanMode(modes, PtyMode.OPOST, true)) {
            flags |= NativePtyProcess.OUTPUT_POST_PROCESSING;
        }
        if (booleanMode(modes, PtyMode.ONLCR, true)) {
            flags |= NativePtyProcess.OUTPUT_MAP_NEWLINE_TO_CRLF;
        }
        if (booleanMode(modes, PtyMode.OCRNL, false)) {
            flags |= NativePtyProcess.OUTPUT_MAP_CARRIAGE_RETURN_TO_NEWLINE;
        }
        if (booleanMode(modes, PtyMode.ONOCR, false)) {
            flags |= NativePtyProcess.OUTPUT_DISCARD_CARRIAGE_RETURN_AT_COLUMN_ZERO;
        }
        if (booleanMode(modes, PtyMode.ONLRET, false)) {
            flags |= NativePtyProcess.OUTPUT_NEWLINE_PERFORMS_CARRIAGE_RETURN;
        }
        if (booleanMode(modes, PtyMode.OLCUC, false)) {
            flags |= NativePtyProcess.OUTPUT_MAP_LOWERCASE_TO_UPPERCASE;
        }
        return flags;
    }

    private static boolean booleanMode(
            Map<PtyMode, Integer> modes, PtyMode mode, boolean fallback) {
        if (modes == null) {
            return fallback;
        }
        Integer value = modes.get(mode);
        return value == null ? fallback : PtyMode.getBooleanSettingValue(value);
    }

    private void writeFailure(String message, boolean pty) {
        OutputStream destination = pty || errorStream == null ? outputStream : errorStream;
        if (destination == null) {
            return;
        }
        String lineEnding = pty ? "\r\n" : "\n";
        String text = "pocketssh: " + (message == null ? "command failed" : message)
                + lineEnding;
        try {
            destination.write(text.getBytes(StandardCharsets.UTF_8));
            destination.flush();
        } catch (IOException ignored) {
            // The channel may already be closed.
        }
    }

    private static String safeMessage(IOException exception) {
        String message = exception.getMessage();
        if (message == null || message.isEmpty()) {
            return "native command failed";
        }
        if (message.length() > 256) {
            return message.substring(0, 256);
        }
        return message;
    }

    private void notifyExit(int status) {
        ExitCallback callback = exitCallback;
        if (callback != null && callbackSent.compareAndSet(false, true)) {
            callback.onExit(status);
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Teardown continues.
            }
        }
    }

    private static void closeQuietly(OutputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Teardown continues.
            }
        }
    }

    @FunctionalInterface
    private interface IoTask {
        void run() throws IOException;
    }
}
