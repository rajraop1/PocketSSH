package com.pocketssh.app.shell;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public final class TerminalOutputStreamTest {
    @Test
    public void convertsOnlyLoneLineFeeds() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TerminalOutputStream terminal = new TerminalOutputStream(bytes, true)) {
            terminal.write("one\ntwo\r\nthree\n".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(
                "one\r\ntwo\r\nthree\r\n",
                bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    public void preservesUnixOutputWhenConversionIsDisabled() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TerminalOutputStream terminal = new TerminalOutputStream(bytes, false)) {
            terminal.write("one\ntwo\n".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals("one\ntwo\n", bytes.toString(StandardCharsets.UTF_8));
    }
}
