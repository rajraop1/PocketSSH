package com.pocketssh.app.shell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.apache.sshd.common.channel.PtyMode;
import org.junit.Test;

import java.io.PrintWriter;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.EnumMap;
import java.util.Map;

public final class TerminalLineReaderTest {
    @Test
    public void canonicalizesCrLfWithoutCreatingAnEmptyLine() throws Exception {
        Capture capture = capture("pwd\r\nnext\n", Map.of());
        try (TerminalLineReader reader = capture.reader) {
            assertEquals("pwd", reader.readLine());
            assertEquals("next", reader.readLine());
            assertNull(reader.readLine());
        }
        assertEquals("pwd\nnext\n", capture.echo.toString());
    }

    @Test
    public void erasesWithDeleteAndBackspace() throws Exception {
        Capture capture = capture("ab\u007fc\bde\n", Map.of());
        try (TerminalLineReader reader = capture.reader) {
            assertEquals("ade", reader.readLine());
        }
        assertEquals("ab\b \bc\b \bde\n", capture.echo.toString());
    }

    @Test
    public void ctrlUAndCtrlWEditThePendingLine() throws Exception {
        Capture capture = capture("one two\u0017three\u0015ok\n", Map.of());
        try (TerminalLineReader reader = capture.reader) {
            assertEquals("ok", reader.readLine());
        }
    }

    @Test
    public void ctrlCCancelsTheLineAndCtrlDEndsInput() throws Exception {
        Capture capture = capture("bad\u0003pwd\n\u0004", Map.of());
        try (TerminalLineReader reader = capture.reader) {
            try {
                reader.readLine();
                fail("Ctrl-C should be a distinct terminal interrupt");
            } catch (TerminalInterruptException expected) {
                // Expected.
            }
            assertEquals("pwd", reader.readLine());
            assertNull(reader.readLine());
        }
        assertEquals("bad^C\npwd\n", capture.echo.toString());
    }

    @Test
    public void ctrlDSubmitsBufferedTextBeforeEndOfInput() throws Exception {
        Capture capture = capture("pwd\u0004\u0004", Map.of());
        try (TerminalLineReader reader = capture.reader) {
            assertEquals("pwd", reader.readLine());
            assertNull(reader.readLine());
        }
    }

    @Test
    public void respectsDisabledEcho() throws Exception {
        EnumMap<PtyMode, Integer> modes = new EnumMap<>(PtyMode.class);
        modes.put(PtyMode.ECHO, 0);
        modes.put(PtyMode.ECHONL, 0);
        Capture capture = capture("secret\n", modes);
        try (TerminalLineReader reader = capture.reader) {
            assertEquals("secret", reader.readLine());
        }
        assertEquals("", capture.echo.toString());
    }

    @Test
    public void commandInterruptIsReportedAndCleared() throws Exception {
        PipedReader source = new PipedReader();
        try (PipedWriter producer = new PipedWriter(source);
             TerminalLineReader reader = new TerminalLineReader(
                     source, new PrintWriter(new StringWriter(), true), Map.of())) {
            reader.beginCommand(Thread.currentThread());
            producer.write(3);
            producer.flush();
            try {
                reader.readLine();
                fail("Ctrl-C should interrupt a running command read");
            } catch (TerminalInterruptException expected) {
                // Expected.
            } finally {
                assertTrue(reader.finishCommand());
            }
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    private static Capture capture(String input, Map<PtyMode, Integer> modes) {
        StringWriter echo = new StringWriter();
        PrintWriter output = new PrintWriter(echo, true);
        return new Capture(
                new TerminalLineReader(new StringReader(input), output, modes),
                echo);
    }

    private static final class Capture {
        private final TerminalLineReader reader;
        private final StringWriter echo;

        private Capture(TerminalLineReader reader, StringWriter echo) {
            this.reader = reader;
            this.echo = echo;
        }
    }
}
