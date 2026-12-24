package com.pocketssh.app.nativeprocess;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.util.Base64;

import com.pocketssh.app.accounts.DefaultAccountMigrationInstrumentation;
import com.pocketssh.app.accounts.UserAccount;
import com.pocketssh.app.accounts.UserStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Device harness for bytes that actually cross the Android kernel PTY line discipline. */
public final class NativePtyInstrumentation extends Instrumentation {
    private static final String OPERATION_PTY = "pty";
    private static final String OPERATION_NATIVE_DF = "native-df";
    private static final String OPERATION_NATIVE_TOOLS = "native-tools";
    private static final String OPERATION_PROVISION_USER = "provision-user";
    private static final String OPERATION_DELETE_USER = "delete-user";
    private static final String OPERATION_DEFAULT_ACCOUNT = "default-account";
    private static final String TEST_USERNAME_PREFIX = "pocketssh_test_";

    private Bundle arguments = Bundle.EMPTY;

    @Override
    public void onCreate(Bundle arguments) {
        this.arguments = arguments == null ? Bundle.EMPTY : new Bundle(arguments);
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        String operation = arguments.getString("operation", OPERATION_PTY);
        try {
            if (OPERATION_PROVISION_USER.equals(operation)) {
                provisionTestUser();
                result.putString(REPORT_KEY_STREAMRESULT, "PocketSSH test user provisioned\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (OPERATION_DELETE_USER.equals(operation)) {
                deleteTestUser();
                result.putString(REPORT_KEY_STREAMRESULT, "PocketSSH test user removed\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (OPERATION_DEFAULT_ACCOUNT.equals(operation)) {
                DefaultAccountMigrationInstrumentation.run(
                        getTargetContext().getApplicationContext());
                result.putString(
                        REPORT_KEY_STREAMRESULT,
                        "PocketSSH default key-user migration checks passed\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (OPERATION_NATIVE_DF.equals(operation)) {
                assertNativeDf();
                result.putString(
                        REPORT_KEY_STREAMRESULT,
                        "PocketSSH native df confinement checks passed\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (OPERATION_NATIVE_TOOLS.equals(operation)) {
                assertNativeTools();
                result.putString(
                        REPORT_KEY_STREAMRESULT,
                        "PocketSSH native chmod and rsync checks passed\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (!OPERATION_PTY.equals(operation)) {
                throw new IllegalArgumentException("unknown instrumentation operation");
            }
            assertBytes(
                    "default ONLCR",
                    "first\r\nsecond\r\n",
                    runPrintf(
                            "first\\nsecond\\n",
                            NativePtyProcess.DEFAULT_OUTPUT_MODE_FLAGS));
            assertBytes(
                    "disabled OPOST",
                    "first\nsecond\n",
                    runPrintf("first\\nsecond\\n", 0));
            assertBytes(
                    "canonical input echo",
                    "typed text\r\n<typed text>\r\n",
                    runEchoedInput("typed text\n"));
            result.putString(REPORT_KEY_STREAMRESULT, "PocketSSH PTY CR/LF checks passed\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString(
                    REPORT_KEY_STREAMRESULT,
                    "PocketSSH instrumentation operation '" + operation
                            + "' failed: " + failure + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void provisionTestUser() throws Exception {
        String username = requireTestUsername();
        String password = requireArgument("password");
        String publicKey = new String(
                Base64.decode(requireArgument("public_key_base64"), Base64.DEFAULT),
                StandardCharsets.UTF_8);
        Context context = getTargetContext().getApplicationContext();
        UserStore users = new UserStore(context);
        if (users.hasStorageError()) {
            throw new IllegalStateException("stored account data could not be read");
        }
        for (UserAccount account : users.list()) {
            if (username.equals(account.username())) {
                throw new IllegalStateException("the test username already exists");
            }
        }
        char[] passwordCharacters = password.toCharArray();
        boolean created = false;
        try {
            users.create(username, passwordCharacters);
            created = true;
            users.addPublicKey(username, publicKey, "Device verification key");
        } finally {
            java.util.Arrays.fill(passwordCharacters, '\0');
            if (created && users.listPublicKeys(username).isEmpty()) {
                users.delete(username);
            }
        }
    }

    private void deleteTestUser() {
        String username = requireTestUsername();
        UserStore users = new UserStore(getTargetContext().getApplicationContext());
        if (users.hasStorageError()) {
            throw new IllegalStateException("stored account data could not be read");
        }
        users.delete(username);
    }

    private void assertNativeDf() throws Exception {
        Context context = getTargetContext().getApplicationContext();
        Path sharedRoot = Files.createTempDirectory(context.getCacheDir().toPath(), "df-root-");
        try (NativeRuntime runtime = new NativeRuntime(context, sharedRoot)) {
            if (!runtime.exposedApplets().contains("df")) {
                throw new AssertionError("native df is not exposed");
            }

            CommandResult bare = runNativeCommand(runtime, "/bin/df", "-Pk");
            assertDfResult("bare df", bare, false, sharedRoot);

            CommandResult explicit = runNativeCommand(runtime, "/bin/df", "-Pk", "/");
            String[] rootFields = assertDfResult(
                    "explicit df", explicit, false, sharedRoot);

            for (String bindPath : Arrays.asList("/bin", "/tmp", "/dev/null")) {
                CommandResult bound = runNativeCommand(
                        runtime, "/bin/df", "-Pk", bindPath);
                String[] boundFields = assertDfResult(
                        "bound-path df " + bindPath, bound, false, sharedRoot);
                if (!rootFields[1].equals(boundFields[1])) {
                    throw new AssertionError(
                            "df measured a runtime bind instead of the shared root: "
                                    + bindPath);
                }
            }

            CommandResult human = runNativeCommand(runtime, "/bin/df", "-h", "/");
            assertDfResult("human df", human, true, sharedRoot);

            CommandResult typeFilter = runNativeCommand(
                    runtime, "/bin/df", "-t", "ext4", "/");
            if (typeFilter.status == 0
                    || !typeFilter.stderr.contains("-t is unavailable in confined mode")) {
                throw new AssertionError(
                        "df -t did not fail clearly: " + typeFilter.stderr);
            }
            assertNoHostLeak(
                    "filesystem-type df",
                    typeFilter.stdout + typeFilter.stderr,
                    sharedRoot);

            CommandResult missing = runNativeCommand(
                    runtime, "/bin/df", "-Pk", "/pocketssh-missing-path");
            if (missing.status == 0) {
                throw new AssertionError("df accepted a missing guest path");
            }
            assertNoHostLeak("missing-path df", missing.stdout + missing.stderr, sharedRoot);

            assertGuestPathHidden(runtime, "/proc/mounts");
            assertGuestPathHidden(runtime, "/system/build.prop");
            assertGuestPathHidden(runtime, "/data/system");
        } finally {
            Files.deleteIfExists(sharedRoot);
        }
    }

    private void assertNativeTools() throws Exception {
        Context context = getTargetContext().getApplicationContext();
        Path sharedRoot = Files.createTempDirectory(
                context.getCacheDir().toPath(), "native-tools-root-");
        try {
            Path sourceDirectory = Files.createDirectories(
                    sharedRoot.resolve("source folder"));
            byte[] expected = "PocketSSH rsync UTF-8: café\n".getBytes(StandardCharsets.UTF_8);
            Files.write(sourceDirectory.resolve("sample file.txt"), expected);
            Files.write(
                    sharedRoot.resolve("mode.txt"),
                    "mode check\n".getBytes(StandardCharsets.UTF_8));

            try (NativeRuntime runtime = new NativeRuntime(context, sharedRoot)) {
                if (!runtime.exposedApplets().containsAll(
                        Arrays.asList("chmod", "rsync", "toybox"))) {
                    throw new AssertionError("native chmod, rsync, or toybox is not exposed");
                }

                CommandResult toyboxList = runNativeCommand(runtime, "/bin/toybox");
                assertCommandSucceeded("toybox command list", toyboxList);
                String toyboxCommands = toyboxList.stdout + toyboxList.stderr;
                if (!toyboxCommands.contains("base32")
                        || !toyboxCommands.contains("wget")) {
                    throw new AssertionError(
                            "full Toybox applet list is missing expected commands: "
                                    + toyboxCommands);
                }

                CommandResult chmod = runNativeCommand(
                        runtime, "/bin/chmod", "600", "/mode.txt");
                assertCommandSucceeded("chmod", chmod);
                CommandResult mode = runNativeCommand(
                        runtime, "/bin/stat", "-c", "%a", "/mode.txt");
                assertCommandSucceeded("stat after chmod", mode);
                if (!"600".equals(mode.stdout.trim())) {
                    throw new AssertionError("chmod produced mode " + mode.stdout.trim());
                }

                CommandResult version = runNativeCommand(runtime, "/bin/rsync", "--version");
                assertCommandSucceeded("rsync --version", version);
                if (!version.stdout.contains("rsync  version 3.5.2")) {
                    throw new AssertionError("unexpected rsync version: " + version.stdout);
                }

                CommandResult copy = runNativeCommand(
                        runtime,
                        "/bin/rsync",
                        "-rt",
                        "--no-perms",
                        "--no-owner",
                        "--no-group",
                        "/source folder/",
                        "/destination folder/");
                assertCommandSucceeded("local rsync", copy);
                byte[] actual = Files.readAllBytes(
                        sharedRoot.resolve("destination folder/sample file.txt"));
                if (!Arrays.equals(expected, actual)) {
                    throw new AssertionError("rsync changed copied file bytes");
                }

                CommandResult daemon = runNativeCommand(runtime, "/bin/rsync", "--daemon");
                if (daemon.status == 0
                        || !daemon.stderr.contains("daemon mode is disabled")) {
                    throw new AssertionError(
                            "rsync daemon mode was not rejected: " + daemon.stderr);
                }
            }
        } finally {
            deleteTree(sharedRoot);
        }
    }

    private static void assertCommandSucceeded(String name, CommandResult result) {
        if (result.status != 0) {
            throw new AssertionError(
                    name + " exited " + result.status + ": " + result.stderr);
        }
    }

    private static CommandResult runNativeCommand(NativeRuntime runtime, String... arguments)
            throws Exception {
        List<String> command = Arrays.asList(arguments);
        try (NativeRuntime.Session session = runtime.openSession("df_test")) {
            Process process = session.startPiped(command, "dumb", false);
            process.getOutputStream().close();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("native command timed out: " + command);
            }
            String stdout = new String(readFully(process.getInputStream()), StandardCharsets.UTF_8);
            String stderr = new String(readFully(process.getErrorStream()), StandardCharsets.UTF_8);
            return new CommandResult(process.exitValue(), stdout, stderr);
        }
    }

    private static String[] assertDfResult(
            String name, CommandResult result, boolean human, Path sharedRoot) {
        if (result.status != 0) {
            throw new AssertionError(
                    name + " exited " + result.status + ": " + result.stderr);
        }
        if (!result.stderr.isEmpty()) {
            throw new AssertionError(name + " wrote stderr: " + result.stderr);
        }
        assertNoHostLeak(name, result.stdout, sharedRoot);

        String[] lines = result.stdout.replace("\r\n", "\n").trim().split("\n");
        if (lines.length != 2) {
            throw new AssertionError(name + " expected one data row: " + result.stdout);
        }
        String header = lines[0];
        if (!header.contains("Filesystem") || !header.contains("Used")
                || !header.contains("Mounted on")
                || (human && (!header.contains("Size") || !header.contains("Avail")
                || !header.contains("Use%")))
                || (!human && (!header.contains("1024-blocks")
                || !header.contains("Available") || !header.contains("Capacity")))) {
            throw new AssertionError(name + " has an unexpected header: " + header);
        }

        String[] fields = lines[1].trim().split("\\s+");
        if (fields.length != 6 || !"shared-folder".equals(fields[0])
                || !fields[4].matches("[0-9]{1,3}%") || !"/".equals(fields[5])) {
            throw new AssertionError(name + " has an unexpected data row: " + lines[1]);
        }
        int percentage = Integer.parseInt(fields[4].substring(0, fields[4].length() - 1));
        if (percentage < 0 || percentage > 100) {
            throw new AssertionError(name + " has an invalid capacity: " + fields[4]);
        }
        if (!human) {
            long total = parseNonnegative(name, "total", fields[1]);
            long used = parseNonnegative(name, "used", fields[2]);
            long available = parseNonnegative(name, "available", fields[3]);
            if (total <= 0 || used > total || available > total) {
                throw new AssertionError(name + " has invalid block counts: " + lines[1]);
            }
        }
        return fields;
    }

    private static long parseNonnegative(String name, String field, String value) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new NumberFormatException("negative");
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new AssertionError(name + " has an invalid " + field + ": " + value);
        }
    }

    private static void assertGuestPathHidden(NativeRuntime runtime, String path)
            throws Exception {
        CommandResult result = runNativeCommand(runtime, "/bin/test", "-e", path);
        if (result.status == 0) {
            throw new AssertionError("confined guest unexpectedly exposes " + path);
        }
    }

    private static void assertNoHostLeak(String name, String output, Path sharedRoot) {
        String hostRoot = sharedRoot.toAbsolutePath().toString();
        if (output.contains(hostRoot) || output.contains("/data/user/")
                || output.contains("/data/app/") || output.contains("/system/")
                || output.contains("/apex/")) {
            throw new AssertionError(name + " exposed an Android host path: " + output);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                    throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private String requireTestUsername() {
        String username = requireArgument("username");
        if (!username.startsWith(TEST_USERNAME_PREFIX)
                || !UserStore.isValidUsername(username)) {
            throw new IllegalArgumentException("unsafe test username");
        }
        return username;
    }

    private String requireArgument(String name) {
        String value = arguments.getString(name, "");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("missing instrumentation argument: " + name);
        }
        return value;
    }

    private static byte[] runPrintf(String format, int outputModeFlags) throws Exception {
        NativePtyProcess process = NativePtyProcess.start(
                new String[] {"/system/bin/sh", "-c", "printf '" + format + "'"},
                new String[] {"PATH=/system/bin", "TERM=xterm-256color"},
                "/",
                24,
                80,
                outputModeFlags);
        try {
            byte[] output = readFully(process.getInputStream());
            int status = process.waitFor();
            if (status != 0) {
                throw new AssertionError("test shell exited with status " + status);
            }
            return output;
        } finally {
            process.close();
        }
    }

    private static byte[] runEchoedInput(String input) throws Exception {
        NativePtyProcess process = NativePtyProcess.start(
                new String[] {
                        "/system/bin/sh",
                        "-c",
                        "IFS= read line; printf '<%s>\\n' \"$line\""
                },
                new String[] {"PATH=/system/bin", "TERM=xterm-256color"},
                "/",
                24,
                80,
                NativePtyProcess.DEFAULT_OUTPUT_MODE_FLAGS);
        try {
            OutputStream terminalInput = process.getOutputStream();
            terminalInput.write(input.getBytes(StandardCharsets.US_ASCII));
            terminalInput.flush();
            byte[] output = readFully(process.getInputStream());
            int status = process.waitFor();
            if (status != 0) {
                throw new AssertionError("input test shell exited with status " + status);
            }
            return output;
        } finally {
            process.close();
        }
    }

    private static byte[] readFully(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[256];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            if (count > 0) {
                output.write(buffer, 0, count);
            }
        }
        return output.toByteArray();
    }

    private static void assertBytes(String name, String expected, byte[] actual) {
        String actualText = new String(actual, StandardCharsets.US_ASCII);
        if (!expected.equals(actualText)) {
            throw new AssertionError(
                    name + " expected " + escaped(expected) + " but received "
                            + escaped(actualText));
        }
    }

    private static String escaped(String value) {
        return value.replace("\r", "\\r").replace("\n", "\\n");
    }

    private static final class CommandResult {
        private final int status;
        private final String stdout;
        private final String stderr;

        private CommandResult(int status, String stdout, String stderr) {
            this.status = status;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }
}
