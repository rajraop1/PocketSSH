package com.pocketssh.app.shell;

import org.apache.sshd.common.file.FileSystemAware;
import org.apache.sshd.common.channel.PtyMode;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Thin Apache MINA adapter around the MINA-independent {@link ConfinedShell}. */
public final class ConfinedSshCommand implements Command, FileSystemAware {
    private final String rawCommand;
    private final boolean interactive;
    private final AtomicBoolean callbackSent = new AtomicBoolean();

    private volatile InputStream inputStream;
    private volatile OutputStream outputStream;
    private volatile OutputStream errorStream;
    private volatile ExitCallback exitCallback;
    private volatile FileSystem fileSystem;
    private volatile Thread worker;
    private volatile TerminalLineReader terminalInput;

    public ConfinedSshCommand(String rawCommand, boolean interactive) {
        this.rawCommand = rawCommand;
        this.interactive = interactive;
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
    public void setFileSystem(FileSystem fileSystem) {
        this.fileSystem = fileSystem;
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
        if (fileSystem == null) {
            throw new IOException("rooted filesystem was not injected");
        }

        String username = channel.getSession().getUsername();
        Thread thread = new Thread(
                () -> runCommand(username, environment),
                "pocketssh-confined-shell");
        thread.setDaemon(true);
        worker = thread;
        environment.addSignalListener((ignored, signal) -> {
            TerminalLineReader terminal = terminalInput;
            if (terminal != null) {
                terminal.interruptFromSignal();
                return;
            }
            Thread running = worker;
            if (running != null) {
                running.interrupt();
            }
        }, Signal.INT);
        thread.start();
    }

    @Override
    public synchronized void destroy(ChannelSession channel) {
        TerminalLineReader terminal = terminalInput;
        terminalInput = null;
        if (terminal != null) {
            try {
                terminal.close();
            } catch (IOException ignored) {
                // Channel teardown continues.
            }
        }
        Thread running = worker;
        worker = null;
        if (running != null) {
            running.interrupt();
        }
        InputStream stream = inputStream;
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Channel teardown continues.
            }
        }
    }

    private void runCommand(String username, Environment environment) {
        int status = 1;
        boolean hasPty = interactive && hasPty(environment);
        Map<PtyMode, Integer> modes = environment.getPtyModes();
        boolean convertLineFeeds = hasPty
                && booleanMode(modes, PtyMode.OPOST, true)
                && booleanMode(modes, PtyMode.ONLCR, true);
        OutputStream terminalOutput = hasPty
                ? new TerminalOutputStream(outputStream, convertLineFeeds)
                : outputStream;
        PrintWriter standardOutput = new PrintWriter(
                new OutputStreamWriter(terminalOutput, StandardCharsets.UTF_8), true);
        try {
            BufferedReader reader;
            if (hasPty) {
                TerminalLineReader terminal = new TerminalLineReader(
                        new InputStreamReader(inputStream, StandardCharsets.UTF_8),
                        standardOutput,
                        modes);
                terminalInput = terminal;
                reader = terminal;
            } else {
                reader = new BufferedReader(
                        new InputStreamReader(inputStream, StandardCharsets.UTF_8));
            }
            ConfinedShell shell = new ConfinedShell(
                    username, fileSystem, reader, standardOutput, hasPty);
            if (interactive) {
                status = shell.run();
            } else {
                status = shell.executeLine(rawCommand == null ? "" : rawCommand).status();
            }
        } catch (Exception exception) {
            OutputStream rawErrors = errorStream == null ? outputStream : errorStream;
            OutputStream terminalErrors = hasPty
                    ? new TerminalOutputStream(rawErrors, convertLineFeeds)
                    : rawErrors;
            PrintWriter errors = errorStream == null
                    ? standardOutput
                    : new PrintWriter(new OutputStreamWriter(
                            terminalErrors, StandardCharsets.UTF_8), true);
            String message = exception.getMessage();
            errors.println("shell: " + (message == null ? "command failed" : message));
        } finally {
            terminalInput = null;
            standardOutput.flush();
            notifyExit(status);
        }
    }

    private static boolean hasPty(Environment environment) {
        Map<String, String> variables = environment.getEnv();
        return variables != null && variables.containsKey(Environment.ENV_TERM);
    }

    private static boolean booleanMode(
            Map<PtyMode, Integer> modes, PtyMode mode, boolean fallback) {
        if (modes == null) {
            return fallback;
        }
        Integer value = modes.get(mode);
        return value == null ? fallback : PtyMode.getBooleanSettingValue(value);
    }

    private void notifyExit(int status) {
        ExitCallback callback = exitCallback;
        if (callback != null && callbackSent.compareAndSet(false, true)) {
            callback.onExit(status);
        }
    }
}
