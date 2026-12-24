package com.pocketssh.app.shell;

import org.apache.sshd.common.channel.PtyMode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.Reader;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small, confined PTY line discipline for a custom MINA shell.
 *
 * <p>There is no OS pseudo-terminal behind {@code Command}; OpenSSH sends raw
 * keystrokes and expects the remote PTY to echo and edit them. This reader
 * supplies the canonical behavior Pocket SSH needs without invoking a system
 * shell or native process.</p>
 */
final class TerminalLineReader extends BufferedReader {
    private static final int MAX_LINE_CHARS = 65_536;
    private static final int QUEUE_CAPACITY = 64;
    private static final int DISABLED_CHARACTER = -1;

    private final Reader source;
    private final PrintWriter terminalOutput;
    private final BlockingQueue<InputEvent> events = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean rawKeyMode = new AtomicBoolean();
    private final Object commandLock = new Object();

    private final boolean echo;
    private final boolean echoErase;
    private final boolean echoNewline;
    private final boolean echoControls;
    private final boolean ignoreCarriageReturn;
    private final boolean carriageReturnToLineFeed;
    private final boolean lineFeedToCarriageReturn;
    private final int interruptCharacter;
    private final int eofCharacter;
    private final int eraseCharacter;
    private final int killCharacter;
    private final int wordEraseCharacter;
    private final Thread inputPump;

    private volatile boolean endOfInput;
    private boolean commandRunning;
    private boolean commandInterrupted;
    private Thread commandThread;

    TerminalLineReader(
            Reader source,
            PrintWriter terminalOutput,
            Map<PtyMode, Integer> requestedModes) {
        super(Objects.requireNonNull(source, "source"));
        this.source = source;
        this.terminalOutput = Objects.requireNonNull(terminalOutput, "terminalOutput");

        Map<PtyMode, Integer> modes = new EnumMap<>(PtyMode.class);
        if (requestedModes != null) {
            modes.putAll(requestedModes);
        }
        echo = booleanMode(modes, PtyMode.ECHO, true);
        echoErase = booleanMode(modes, PtyMode.ECHOE, true);
        echoNewline = booleanMode(modes, PtyMode.ECHONL, true);
        echoControls = booleanMode(modes, PtyMode.ECHOCTL, true);
        ignoreCarriageReturn = booleanMode(modes, PtyMode.IGNCR, false);
        carriageReturnToLineFeed = booleanMode(modes, PtyMode.ICRNL, true);
        lineFeedToCarriageReturn = booleanMode(modes, PtyMode.INLCR, false);
        interruptCharacter = characterMode(modes, PtyMode.VINTR, 3);
        eofCharacter = characterMode(modes, PtyMode.VEOF, 4);
        eraseCharacter = characterMode(modes, PtyMode.VERASE, 127);
        killCharacter = characterMode(modes, PtyMode.VKILL, 21);
        wordEraseCharacter = characterMode(modes, PtyMode.VWERASE, 23);

        inputPump = new Thread(this::pumpInput, "pocketssh-terminal-input");
        inputPump.setDaemon(true);
        inputPump.start();
    }

    @Override
    public String readLine() throws IOException {
        if (endOfInput) {
            return null;
        }
        InputEvent event = takeEvent();
        return switch (event.type) {
            case LINE -> event.line;
            case KEY -> event.key == '\n' ? "" : Character.toString(event.key);
            case INTERRUPT -> throw new TerminalInterruptException();
            case EOF -> {
                endOfInput = true;
                yield null;
            }
        };
    }

    /** Reads one pager key without requiring Enter and without echoing it. */
    int readKey() throws IOException {
        if (endOfInput) {
            return -1;
        }
        rawKeyMode.set(true);
        try {
            InputEvent event = takeEvent();
            return switch (event.type) {
                case KEY -> event.key;
                case LINE -> event.line.isEmpty() ? '\n' : event.line.codePointAt(0);
                case INTERRUPT -> throw new TerminalInterruptException();
                case EOF -> {
                    endOfInput = true;
                    yield -1;
                }
            };
        } finally {
            rawKeyMode.set(false);
        }
    }

    void beginCommand(Thread thread) {
        synchronized (commandLock) {
            commandThread = Objects.requireNonNull(thread, "thread");
            commandInterrupted = false;
            commandRunning = true;
        }
    }

    boolean finishCommand() {
        boolean interrupted;
        synchronized (commandLock) {
            interrupted = commandInterrupted;
            commandInterrupted = false;
            commandRunning = false;
            commandThread = null;
        }
        // Clear only the interrupt delivered by Ctrl-C. Lifecycle interrupts must survive.
        if (interrupted) {
            Thread.interrupted();
        }
        return interrupted;
    }

    boolean commandWasInterrupted() {
        synchronized (commandLock) {
            return commandInterrupted;
        }
    }

    void interruptFromSignal() {
        echoInterrupt();
        dispatchInterrupt();
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        rawKeyMode.set(false);
        inputPump.interrupt();
        events.clear();
        events.offer(InputEvent.eof());
        super.close();
    }

    private InputEvent takeEvent() throws IOException {
        try {
            return events.take();
        } catch (InterruptedException exception) {
            synchronized (commandLock) {
                if (commandInterrupted) {
                    throw new TerminalInterruptException();
                }
            }
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted =
                    new InterruptedIOException("terminal input interrupted");
            interrupted.initCause(exception);
            throw interrupted;
        }
    }

    private void pumpInput() {
        StringBuilder line = new StringBuilder();
        boolean swallowLineFeed = false;
        int escapeState = 0;
        try {
            while (!closed.get()) {
                int raw = source.read();
                if (raw < 0) {
                    if (line.length() > 0) {
                        enqueue(InputEvent.line(line.toString()));
                    }
                    enqueue(InputEvent.eof());
                    return;
                }

                int current = raw;
                if (swallowLineFeed) {
                    swallowLineFeed = false;
                    if (current == '\n') {
                        continue;
                    }
                }

                if (escapeState != 0) {
                    if (escapeState == 1 && (current == '[' || current == 'O')) {
                        escapeState = 2;
                        continue;
                    }
                    if (escapeState == 2 && current >= 0x40 && current <= 0x7e) {
                        escapeState = 0;
                        continue;
                    }
                    if (escapeState == 1 || current < 0x20 || current > 0x7e) {
                        escapeState = 0;
                    }
                    continue;
                }
                if (current == 0x1b) {
                    escapeState = 1;
                    continue;
                }

                if (current == interruptCharacter) {
                    line.setLength(0);
                    echoInterrupt();
                    dispatchInterrupt();
                    continue;
                }
                if (current == eofCharacter) {
                    if (line.length() == 0) {
                        enqueue(InputEvent.eof());
                        return;
                    }
                    echoLineBreak();
                    enqueue(InputEvent.line(line.toString()));
                    line.setLength(0);
                    continue;
                }

                if (rawKeyMode.compareAndSet(true, false)) {
                    if (current == '\r' || current == '\n') {
                        enqueue(InputEvent.key('\n'));
                    } else {
                        enqueue(InputEvent.key(current));
                    }
                    continue;
                }

                if (current == '\r') {
                    if (ignoreCarriageReturn) {
                        continue;
                    }
                    if (carriageReturnToLineFeed) {
                        current = '\n';
                    }
                    swallowLineFeed = true;
                } else if (current == '\n' && lineFeedToCarriageReturn) {
                    current = '\r';
                }
                if (current == '\r' || current == '\n') {
                    echoLineBreak();
                    enqueue(InputEvent.line(line.toString()));
                    line.setLength(0);
                    continue;
                }

                if (current == eraseCharacter || current == 8 || current == 127) {
                    eraseLastCodePoint(line);
                    continue;
                }
                if (current == killCharacter) {
                    while (line.length() > 0) {
                        eraseLastCodePoint(line);
                    }
                    continue;
                }
                if (current == wordEraseCharacter) {
                    eraseWord(line);
                    continue;
                }
                if (current != '\t' && (current < 0x20 || current == 0x7f)) {
                    ringBell();
                    continue;
                }
                if (line.length() >= MAX_LINE_CHARS) {
                    ringBell();
                    continue;
                }
                line.append((char) current);
                echoCharacter((char) current);
            }
        } catch (IOException exception) {
            if (!closed.get()) {
                enqueueQuietly(InputEvent.eof());
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void dispatchInterrupt() {
        Thread target = null;
        boolean queueInterrupt = false;
        synchronized (commandLock) {
            if (commandRunning) {
                commandInterrupted = true;
                target = commandThread;
            } else {
                queueInterrupt = true;
            }
        }
        if (target != null) {
            target.interrupt();
        } else if (queueInterrupt) {
            enqueueQuietly(InputEvent.interrupt());
        }
    }

    private void enqueue(InputEvent event) throws InterruptedException {
        events.put(event);
    }

    private void enqueueQuietly(InputEvent event) {
        try {
            events.put(event);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void eraseLastCodePoint(StringBuilder line) {
        if (line.length() == 0) {
            ringBell();
            return;
        }
        int codePoint = line.codePointBefore(line.length());
        line.delete(line.length() - Character.charCount(codePoint), line.length());
        if (echo) {
            if (echoErase) {
                writeEcho("\b \b");
            } else {
                writeEcho("\b");
            }
        }
    }

    private void eraseWord(StringBuilder line) {
        while (line.length() > 0) {
            int codePoint = line.codePointBefore(line.length());
            if (!Character.isWhitespace(codePoint)) {
                break;
            }
            eraseLastCodePoint(line);
        }
        while (line.length() > 0) {
            int codePoint = line.codePointBefore(line.length());
            if (Character.isWhitespace(codePoint)) {
                break;
            }
            eraseLastCodePoint(line);
        }
    }

    private void echoCharacter(char character) {
        if (echo) {
            writeEcho(Character.toString(character));
        }
    }

    private void echoLineBreak() {
        if (echo || echoNewline) {
            writeEcho("\n");
        }
    }

    private void echoInterrupt() {
        if (!echo) {
            return;
        }
        writeEcho(echoControls ? "^C\n" : "\n");
    }

    private void ringBell() {
        if (echo) {
            writeEcho("\u0007");
        }
    }

    private void writeEcho(String value) {
        synchronized (terminalOutput) {
            terminalOutput.print(value);
            terminalOutput.flush();
        }
    }

    private static boolean booleanMode(
            Map<PtyMode, Integer> modes, PtyMode mode, boolean fallback) {
        Integer value = modes.get(mode);
        return value == null ? fallback : PtyMode.getBooleanSettingValue(value);
    }

    private static int characterMode(
            Map<PtyMode, Integer> modes, PtyMode mode, int fallback) {
        Integer value = modes.get(mode);
        if (value == null) {
            return fallback;
        }
        int character = value & 0xff;
        return character == 0xff ? DISABLED_CHARACTER : character;
    }

    private enum EventType {
        LINE,
        KEY,
        INTERRUPT,
        EOF
    }

    private static final class InputEvent {
        private final EventType type;
        private final String line;
        private final int key;

        private InputEvent(EventType type, String line, int key) {
            this.type = type;
            this.line = line;
            this.key = key;
        }

        private static InputEvent line(String line) {
            return new InputEvent(EventType.LINE, line, -1);
        }

        private static InputEvent key(int key) {
            return new InputEvent(EventType.KEY, "", key);
        }

        private static InputEvent interrupt() {
            return new InputEvent(EventType.INTERRUPT, "", -1);
        }

        private static InputEvent eof() {
            return new InputEvent(EventType.EOF, "", -1);
        }
    }
}
