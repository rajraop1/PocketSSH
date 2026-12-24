package com.pocketssh.app.nativeprocess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

public final class NativeRuntimeTest {
    @Test
    public void execCommandUsesGuestShellForStandardSshSemantics() {
        assertEquals(
                Arrays.asList("/bin/sh", "-c", "find 'folder name' | head -1"),
                shellCommand("find 'folder name' | head -1"));
    }

    @Test
    public void execCommandAllowsNewlinesAndEmptyCommands() {
        assertEquals(
                Arrays.asList("/bin/sh", "-c", "printf first\nprintf second"),
                shellCommand("printf first\nprintf second"));
        assertEquals(Arrays.asList("/bin/sh", "-c", ""), shellCommand(""));
    }

    @Test
    public void execCommandRejectsNul() {
        assertThrows(
                IllegalArgumentException.class,
                () -> shellCommand("echo before\0echo after"));
    }

    @Test
    public void execCommandAcceptsDocumentedMaximumLength() {
        String command = String.join("", Collections.nCopies(16 * 1024, "x"));
        assertEquals(command, shellCommand(command).get(2));
        assertThrows(IllegalArgumentException.class, () -> shellCommand(command + "x"));
    }

    @Test
    public void commandEnvironmentKeepsProotGlueOutOfSharedRoot() {
        Map<String, String> environment = NativeRuntime.buildCommandEnvironment(
                "alice",
                "xterm-256color",
                true,
                "/app/lib/libpocketssh_proot_loader.so",
                "/app/cache/proot-session");

        assertEquals("1", environment.get("PROOT_DONT_POLLUTE_ROOTFS"));
        assertEquals("/app/cache/proot-session", environment.get("PROOT_TMP_DIR"));
        assertEquals("/", environment.get("HOME"));
        assertEquals("/bin", environment.get("PATH"));
        assertEquals("/tmp", environment.get("TMPDIR"));
    }

    private static java.util.List<String> shellCommand(String rawCommand) {
        return NativeRuntime.buildExecShellCommandForTest(rawCommand);
    }
}
