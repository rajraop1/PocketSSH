package com.pocketssh.app.shell;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * A small, in-process command shell whose filesystem operations are confined
 * to one canonical root. No command launches an Android or system shell.
 *
 * <p>The {@link FileSystem} constructor is intended for a MINA rooted virtual
 * filesystem. The {@link Path} constructor is convenient for direct use and
 * tests. Commands always parse paths through the injected filesystem.</p>
 */
public final class ConfinedShell {
    private static final java.nio.file.LinkOption[] NO_FOLLOW = {NOFOLLOW_LINKS};
    private static final int DEFAULT_HEAD_LINES = 10;
    private static final int DEFAULT_PAGE_LINES = 20;
    private static final int MAX_TREE_ENTRIES = 100_000;
    private static final long MAX_EDITOR_BYTES = 4L * 1024L * 1024L;
    private static final int MAX_EDITOR_LINES = 100_000;

    private final String username;
    private final BufferedReader input;
    private final PrintWriter output;
    private final boolean interactive;
    private final ConfinedPathResolver paths;

    private Path cwd;
    private boolean exitRequested;
    private int requestedExitStatus;
    private int lastStatus;

    public ConfinedShell(
            String username,
            FileSystem fileSystem,
            BufferedReader input,
            PrintWriter output,
            boolean interactive) throws IOException {
        this(username, new ConfinedPathResolver(fileSystem), input, output, interactive);
    }

    public ConfinedShell(
            String username,
            Path root,
            BufferedReader input,
            PrintWriter output,
            boolean interactive) throws IOException {
        this(username, new ConfinedPathResolver(root), input, output, interactive);
    }

    private ConfinedShell(
            String username,
            ConfinedPathResolver paths,
            BufferedReader input,
            PrintWriter output,
            boolean interactive) {
        this.username = validateUsername(username);
        this.paths = paths;
        this.input = Objects.requireNonNull(input, "input");
        this.output = Objects.requireNonNull(output, "output");
        this.interactive = interactive;
        cwd = paths.root();
    }

    /** Runs until EOF or the {@code exit} command and returns the shell status. */
    public int run() throws IOException {
        while (!exitRequested) {
            if (interactive) {
                output.print(username + "@pocketssh:" + workingDirectory() + "$ ");
                output.flush();
            }

            String line;
            try {
                line = input.readLine();
            } catch (TerminalInterruptException interrupted) {
                lastStatus = 130;
                continue;
            }
            if (line == null) {
                break;
            }
            executeLine(line);
        }
        output.flush();
        return exitRequested ? requestedExitStatus : lastStatus;
    }

    /** Executes one already-read line without invoking an external process. */
    public ExecutionResult executeLine(String line) {
        Objects.requireNonNull(line, "line");
        if (exitRequested) {
            return new ExecutionResult(requestedExitStatus, true);
        }

        TerminalLineReader terminal = input instanceof TerminalLineReader
                ? (TerminalLineReader) input
                : null;
        if (terminal != null) {
            terminal.beginCommand(Thread.currentThread());
        }
        try {
            final List<String> words;
            try {
                words = ShellTokenizer.tokenize(line);
            } catch (ShellTokenizer.TokenizeException exception) {
                error("shell", exception.getMessage());
                lastStatus = 2;
                return new ExecutionResult(lastStatus, false);
            }

            if (words.isEmpty()) {
                lastStatus = 0;
                return new ExecutionResult(0, false);
            }

            String command = words.get(0).toLowerCase(Locale.ROOT);
            List<String> arguments = words.subList(1, words.size());
            try {
                lastStatus = dispatch(command, arguments);
            } catch (TerminalInterruptException interrupted) {
                lastStatus = 130;
            } catch (UsageException exception) {
                error(command, exception.getMessage());
                lastStatus = 2;
            } catch (IOException | SecurityException exception) {
                if (terminal != null && terminal.commandWasInterrupted()) {
                    lastStatus = 130;
                } else {
                    String message = exception.getMessage();
                    error(command, message == null ? exception.getClass().getSimpleName() : message);
                    lastStatus = 1;
                }
            } catch (RuntimeException exception) {
                // A provider can throw runtime exceptions for unsupported operations.
                // Do not let one malformed command terminate the SSH session.
                if (terminal != null && terminal.commandWasInterrupted()) {
                    lastStatus = 130;
                } else {
                    String message = exception.getMessage();
                    error(command, message == null ? "operation failed" : message);
                    lastStatus = 1;
                }
            }
        } finally {
            if (terminal != null && terminal.finishCommand()) {
                lastStatus = 130;
            }
            output.flush();
        }
        return new ExecutionResult(lastStatus, exitRequested);
    }

    public String workingDirectory() {
        try {
            return paths.display(cwd);
        } catch (IOException impossible) {
            return "/";
        }
    }

    public boolean isExitRequested() {
        return exitRequested;
    }

    private int dispatch(String command, List<String> arguments) throws IOException, UsageException {
        checkCommandInterrupted();
        return switch (command) {
            case "pwd" -> pwd(arguments);
            case "cd" -> cd(arguments);
            case "ls" -> ls(arguments);
            case "mkdir" -> mkdir(arguments);
            case "rm" -> rm(arguments);
            case "cp" -> cp(arguments);
            case "mv" -> mv(arguments);
            case "touch" -> touch(arguments);
            case "cat" -> cat(arguments);
            case "head" -> head(arguments);
            case "tail" -> tail(arguments);
            case "find" -> find(arguments);
            case "grep" -> grep(arguments);
            case "less" -> less(arguments);
            case "vim", "vi" -> vim(arguments);
            case "wc" -> wc(arguments);
            case "tree" -> tree(arguments);
            case "stat" -> stat(arguments);
            case "du" -> du(arguments);
            case "df" -> df(arguments);
            case "sha256sum" -> sha256sum(arguments);
            case "base64" -> base64(arguments);
            case "date" -> date(arguments);
            case "echo" -> echo(arguments);
            case "clear" -> clear(arguments);
            case "whoami" -> whoami(arguments);
            case "help" -> help(arguments);
            case "exit", "logout" -> exit(arguments);
            default -> {
                error(command, "command not found");
                yield 127;
            }
        };
    }

    private int pwd(List<String> arguments) throws UsageException, IOException {
        requireNoArguments(arguments, "usage: pwd");
        output.println(paths.display(cwd));
        return 0;
    }

    private int cd(List<String> arguments) throws UsageException, IOException {
        if (arguments.size() > 1) {
            throw new UsageException("usage: cd [directory]");
        }
        Path target = paths.resolveExisting(cwd, arguments.isEmpty() ? "/" : arguments.get(0));
        if (!Files.isDirectory(target, NO_FOLLOW)) {
            throw new IOException(paths.display(target) + ": not a directory");
        }
        cwd = target;
        return 0;
    }

    private int ls(List<String> arguments) throws UsageException, IOException {
        boolean longFormat = false;
        boolean showAll = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && argument.startsWith("-") && argument.length() > 1) {
                for (int index = 1; index < argument.length(); index++) {
                    char flag = argument.charAt(index);
                    if (flag == 'l') {
                        longFormat = true;
                    } else if (flag == 'a') {
                        showAll = true;
                    } else {
                        throw new UsageException("usage: ls [-la] [path ...]");
                    }
                }
            } else {
                operands.add(argument);
            }
        }
        if (operands.isEmpty()) {
            operands.add(".");
        }

        boolean headings = operands.size() > 1;
        for (int index = 0; index < operands.size(); index++) {
            checkCommandInterrupted();
            Path target = paths.resolveExisting(cwd, operands.get(index));
            if (headings) {
                if (index > 0) {
                    output.println();
                }
                output.println(paths.display(target) + ":");
            }
            if (Files.isDirectory(target, NO_FOLLOW)) {
                List<Path> entries = listDirectory(target, showAll);
                for (Path entry : entries) {
                    checkCommandInterrupted();
                    printListEntry(entry, longFormat);
                }
            } else {
                printListEntry(target, longFormat);
            }
        }
        return 0;
    }

    private int mkdir(List<String> arguments) throws UsageException, IOException {
        boolean parents = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && "-p".equals(argument)) {
                parents = true;
            } else if (options && argument.startsWith("-")) {
                throw new UsageException("usage: mkdir [-p] directory ...");
            } else {
                operands.add(argument);
            }
        }
        if (operands.isEmpty()) {
            throw new UsageException("usage: mkdir [-p] directory ...");
        }

        for (String operand : operands) {
            checkCommandInterrupted();
            Path target = paths.resolveForCreate(cwd, operand);
            if (parents) {
                createDirectories(target);
            } else {
                requireExistingDirectory(target.getParent());
                Files.createDirectory(target);
                paths.ensureNoSymlinks(target);
            }
        }
        return 0;
    }

    private int rm(List<String> arguments) throws UsageException, IOException {
        boolean recursive = false;
        boolean force = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && argument.startsWith("-") && argument.length() > 1) {
                for (int index = 1; index < argument.length(); index++) {
                    char flag = argument.charAt(index);
                    if (flag == 'r' || flag == 'R') {
                        recursive = true;
                    } else if (flag == 'f') {
                        force = true;
                    } else {
                        throw new UsageException("usage: rm [-rf] path ...");
                    }
                }
            } else {
                operands.add(argument);
            }
        }
        if (operands.isEmpty()) {
            if (force) {
                return 0;
            }
            throw new UsageException("usage: rm [-rf] path ...");
        }

        for (String operand : operands) {
            checkCommandInterrupted();
            final Path target;
            try {
                target = paths.resolveExisting(cwd, operand);
            } catch (NoSuchFileException exception) {
                if (force) {
                    continue;
                }
                throw exception;
            }
            rejectRootMutation(target, "remove");
            if (Files.isDirectory(target, NO_FOLLOW)) {
                if (!recursive) {
                    throw new IOException(paths.display(target) + ": is a directory; use -r");
                }
                if (cwd.startsWith(target)) {
                    throw new IOException("refusing to remove the current directory or its parent");
                }
                deleteTree(target);
            } else {
                Files.delete(target);
            }
        }
        return 0;
    }

    private int cp(List<String> arguments) throws UsageException, IOException {
        boolean recursive = false;
        boolean force = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && argument.startsWith("-") && argument.length() > 1) {
                for (int index = 1; index < argument.length(); index++) {
                    char flag = argument.charAt(index);
                    if (flag == 'r' || flag == 'R') {
                        recursive = true;
                    } else if (flag == 'f') {
                        force = true;
                    } else {
                        throw new UsageException("usage: cp [-rf] source destination");
                    }
                }
            } else {
                operands.add(argument);
            }
        }
        if (operands.size() != 2) {
            throw new UsageException("usage: cp [-rf] source destination");
        }

        Path source = paths.resolveExisting(cwd, operands.get(0));
        rejectRootMutation(source, "copy");
        Path destination = destinationFor(source, operands.get(1));
        rejectRootMutation(destination, "replace");
        rejectSameFile(source, destination);

        if (Files.isDirectory(source, NO_FOLLOW)) {
            if (!recursive) {
                throw new IOException(paths.display(source) + ": is a directory; use -r");
            }
            if (destination.startsWith(source)) {
                throw new IOException("cannot copy a directory into itself");
            }
            if (Files.exists(destination, NO_FOLLOW)) {
                throw new FileAlreadyExistsException(paths.display(destination));
            }
            scanTreeForSymlinks(source, Integer.MAX_VALUE);
            copyTree(source, destination);
        } else {
            requireRegularFile(source);
            copyFile(source, destination, force);
        }
        return 0;
    }

    private int mv(List<String> arguments) throws UsageException, IOException {
        boolean force = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && "-f".equals(argument)) {
                force = true;
            } else if (options && argument.startsWith("-")) {
                throw new UsageException("usage: mv [-f] source destination");
            } else {
                operands.add(argument);
            }
        }
        if (operands.size() != 2) {
            throw new UsageException("usage: mv [-f] source destination");
        }

        Path source = paths.resolveExisting(cwd, operands.get(0));
        rejectRootMutation(source, "move");
        Path destination = destinationFor(source, operands.get(1));
        rejectRootMutation(destination, "replace");
        rejectSameFile(source, destination);
        if (Files.isDirectory(source, NO_FOLLOW)) {
            if (destination.startsWith(source)) {
                throw new IOException("cannot move a directory into itself");
            }
            scanTreeForSymlinks(source, Integer.MAX_VALUE);
        }
        if (Files.exists(destination, NO_FOLLOW) && !force) {
            throw new FileAlreadyExistsException(paths.display(destination));
        }
        requireExistingDirectory(destination.getParent());
        Path movedCwdSuffix = cwd.startsWith(source) ? source.relativize(cwd) : null;
        try {
            if (force) {
                Files.move(source, destination, ATOMIC_MOVE, REPLACE_EXISTING);
            } else {
                Files.move(source, destination, ATOMIC_MOVE);
            }
        } catch (AtomicMoveNotSupportedException exception) {
            if (force) {
                Files.move(source, destination, REPLACE_EXISTING);
            } else {
                Files.move(source, destination);
            }
        }
        paths.ensureNoSymlinks(destination);
        if (movedCwdSuffix != null) {
            cwd = destination.resolve(movedCwdSuffix).normalize();
            paths.ensureNoSymlinks(cwd);
        }
        return 0;
    }

    private int touch(List<String> arguments) throws UsageException, IOException {
        if (arguments.isEmpty()) {
            throw new UsageException("usage: touch file ...");
        }
        for (String argument : arguments) {
            checkCommandInterrupted();
            Path target = paths.resolveForCreate(cwd, argument);
            rejectRootMutation(target, "touch");
            if (Files.exists(target, NO_FOLLOW)) {
                requireRegularFile(target);
                Files.setLastModifiedTime(target, FileTime.fromMillis(System.currentTimeMillis()));
            } else {
                requireExistingDirectory(target.getParent());
                try (SeekableByteChannel ignored =
                             Files.newByteChannel(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS)) {
                    // Creating and closing the channel is the operation.
                }
                paths.ensureNoSymlinks(target);
            }
        }
        return 0;
    }

    private int cat(List<String> arguments) throws UsageException, IOException {
        if (arguments.isEmpty()) {
            throw new UsageException("usage: cat file ...");
        }
        for (String argument : arguments) {
            checkCommandInterrupted();
            Path file = paths.resolveExisting(cwd, argument);
            requireRegularFile(file);
            try (BufferedReader reader = openTextReader(file)) {
                char[] buffer = new char[8192];
                int count;
                while ((count = reader.read(buffer)) >= 0) {
                    checkCommandInterrupted();
                    output.write(buffer, 0, count);
                }
            }
        }
        return 0;
    }

    private int head(List<String> arguments) throws UsageException, IOException {
        LineCommandArguments parsed = parseLineCommand(arguments, "head");
        boolean headings = parsed.files.size() > 1;
        for (int fileIndex = 0; fileIndex < parsed.files.size(); fileIndex++) {
            checkCommandInterrupted();
            Path file = paths.resolveExisting(cwd, parsed.files.get(fileIndex));
            requireRegularFile(file);
            if (headings) {
                printFileHeading(fileIndex, file);
            }
            try (BufferedReader reader = openTextReader(file)) {
                for (int line = 0; line < parsed.lines; line++) {
                    checkCommandInterrupted();
                    String value = reader.readLine();
                    if (value == null) {
                        break;
                    }
                    output.println(value);
                }
            }
        }
        return 0;
    }

    private int tail(List<String> arguments) throws UsageException, IOException {
        LineCommandArguments parsed = parseLineCommand(arguments, "tail");
        boolean headings = parsed.files.size() > 1;
        for (int fileIndex = 0; fileIndex < parsed.files.size(); fileIndex++) {
            checkCommandInterrupted();
            Path file = paths.resolveExisting(cwd, parsed.files.get(fileIndex));
            requireRegularFile(file);
            if (headings) {
                printFileHeading(fileIndex, file);
            }
            Deque<String> tail = new ArrayDeque<>(Math.max(parsed.lines, 1));
            try (BufferedReader reader = openTextReader(file)) {
                String value;
                while ((value = reader.readLine()) != null) {
                    checkCommandInterrupted();
                    if (parsed.lines == 0) {
                        continue;
                    }
                    if (tail.size() == parsed.lines) {
                        tail.removeFirst();
                    }
                    tail.addLast(value);
                }
            }
            for (String value : tail) {
                output.println(value);
            }
        }
        return 0;
    }

    private int find(List<String> arguments) throws UsageException, IOException {
        String startOperand = ".";
        String namePattern = null;
        Character type = null;
        int maxDepth = Integer.MAX_VALUE;
        int index = 0;
        if (index < arguments.size() && !arguments.get(index).startsWith("-")) {
            startOperand = arguments.get(index++);
        }
        while (index < arguments.size()) {
            String option = arguments.get(index++);
            switch (option) {
                case "-name" -> {
                    if (index >= arguments.size()) {
                        throw new UsageException(findUsage());
                    }
                    namePattern = arguments.get(index++);
                }
                case "-type" -> {
                    if (index >= arguments.size()) {
                        throw new UsageException(findUsage());
                    }
                    String value = arguments.get(index++);
                    if (!"f".equals(value) && !"d".equals(value)) {
                        throw new UsageException(findUsage());
                    }
                    type = value.charAt(0);
                }
                case "-maxdepth" -> {
                    if (index >= arguments.size()) {
                        throw new UsageException(findUsage());
                    }
                    maxDepth = parseNonNegativeInt(arguments.get(index++), "maxdepth");
                }
                default -> throw new UsageException(findUsage());
            }
        }

        Path start = paths.resolveExisting(cwd, startOperand);
        final String requestedName = namePattern;
        final Character requestedType = type;
        final int[] entries = {0};
        Files.walkFileTree(
                start,
                EnumSet.noneOf(FileVisitOption.class),
                maxDepth,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                            Path directory, BasicFileAttributes attributes) throws IOException {
                        verifyVisitedPath(directory, attributes);
                        maybePrintFound(directory, true, requestedName, requestedType, entries);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(
                            Path file, BasicFileAttributes attributes) throws IOException {
                        verifyVisitedPath(file, attributes);
                        maybePrintFound(file, false, requestedName, requestedType, entries);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exception)
                            throws IOException {
                        throw exception;
                    }
                });
        return 0;
    }

    private int grep(List<String> arguments) throws UsageException, IOException {
        boolean ignoreCase = false;
        boolean lineNumbers = false;
        boolean recursive = false;
        int index = 0;
        while (index < arguments.size()) {
            String argument = arguments.get(index);
            if ("--".equals(argument)) {
                index++;
                break;
            }
            if (!argument.startsWith("-") || "-".equals(argument)) {
                break;
            }
            for (int flagIndex = 1; flagIndex < argument.length(); flagIndex++) {
                char flag = argument.charAt(flagIndex);
                if (flag == 'i') {
                    ignoreCase = true;
                } else if (flag == 'n') {
                    lineNumbers = true;
                } else if (flag == 'r' || flag == 'R') {
                    recursive = true;
                } else {
                    throw new UsageException(grepUsage());
                }
            }
            index++;
        }
        if (index >= arguments.size()) {
            throw new UsageException(grepUsage());
        }
        String needle = arguments.get(index++);
        if (index >= arguments.size()) {
            throw new UsageException(grepUsage());
        }
        List<String> operands = arguments.subList(index, arguments.size());
        boolean printNames = operands.size() > 1 || recursive;
        int matches = 0;
        for (String operand : operands) {
            checkCommandInterrupted();
            Path target = paths.resolveExisting(cwd, operand);
            if (Files.isDirectory(target, NO_FOLLOW)) {
                if (!recursive) {
                    throw new IOException(paths.display(target) + ": is a directory; use -r");
                }
                scanTreeForSymlinks(target, Integer.MAX_VALUE);
                List<Path> files = regularFilesUnder(target);
                for (Path file : files) {
                    checkCommandInterrupted();
                    matches += grepFile(file, needle, ignoreCase, lineNumbers, true);
                }
            } else {
                requireRegularFile(target);
                matches += grepFile(target, needle, ignoreCase, lineNumbers, printNames);
            }
        }
        return matches > 0 ? 0 : 1;
    }

    /** Java-only forward pager; it never invokes a native less binary. */
    private int less(List<String> arguments) throws UsageException, IOException {
        if (arguments.size() != 1) {
            throw new UsageException("usage: less file");
        }
        Path file = paths.resolveExisting(cwd, arguments.get(0));
        requireRegularFile(file);
        if (!interactive) {
            return cat(arguments);
        }

        output.println("[PocketSSH Java pager: Enter/Space = next page, q = quit]");
        try (BufferedReader reader = openTextReader(file)) {
            int pageLine = 0;
            String value;
            while ((value = reader.readLine()) != null) {
                checkCommandInterrupted();
                output.println(value);
                pageLine++;
                if (pageLine == DEFAULT_PAGE_LINES) {
                    output.print("--More-- ");
                    output.flush();
                    if (input instanceof TerminalLineReader terminal) {
                        while (true) {
                            int key = terminal.readKey();
                            if (key < 0 || key == 'q' || key == 'Q') {
                                output.print("\r         \r");
                                output.flush();
                                return 0;
                            }
                            if (key == ' ' || key == '\n' || key == '\r') {
                                output.print("\r         \r");
                                output.flush();
                                break;
                            }
                        }
                    } else {
                        String response = input.readLine();
                        if (response == null || response.trim().equalsIgnoreCase("q")) {
                            output.println();
                            return 0;
                        }
                    }
                    pageLine = 0;
                }
            }
        }
        output.println("(END)");
        return 0;
    }

    /** A confined line editor exposed under the familiar vim/vi aliases. */
    private int vim(List<String> arguments) throws UsageException, IOException {
        if (arguments.size() != 1) {
            throw new UsageException("usage: vim file");
        }
        if (!interactive) {
            throw new IOException("the confined line editor requires an interactive session");
        }

        Path file = paths.resolveForCreate(cwd, arguments.get(0));
        rejectRootMutation(file, "edit");
        requireExistingDirectory(file.getParent());
        List<String> lines = new ArrayList<>();
        if (Files.exists(file, NO_FOLLOW)) {
            requireRegularFile(file);
            long size = Files.size(file);
            if (size > MAX_EDITOR_BYTES) {
                throw new IOException("file exceeds the editor limit of 4 MiB");
            }
            try (BufferedReader reader = openTextReader(file)) {
                String value;
                while ((value = reader.readLine()) != null) {
                    checkCommandInterrupted();
                    if (lines.size() == MAX_EDITOR_LINES) {
                        throw new IOException("file exceeds the editor limit of 100000 lines");
                    }
                    lines.add(value);
                }
            }
        }

        boolean dirty = false;
        output.println("PocketSSH confined line editor (not full Vim; no shell or plugins).");
        printEditorHelp();
        while (true) {
            output.print("vim> ");
            output.flush();
            String editorLine = input.readLine();
            if (editorLine == null) {
                output.println("editor input closed; unsaved changes were discarded");
                return dirty ? 1 : 0;
            }
            List<String> editorWords;
            try {
                editorWords = ShellTokenizer.tokenize(editorLine);
            } catch (ShellTokenizer.TokenizeException exception) {
                output.println("editor: " + exception.getMessage());
                continue;
            }
            if (editorWords.isEmpty()) {
                continue;
            }

            String editorCommand = editorWords.get(0).toLowerCase(Locale.ROOT);
            try {
                switch (editorCommand) {
                    case "view", "v" -> editorView(lines, editorWords);
                    case "append", "a" -> {
                        editorAppend(lines, editorWords);
                        dirty = true;
                    }
                    case "replace", "r" -> {
                        editorReplace(lines, editorWords);
                        dirty = true;
                    }
                    case "delete", "d" -> {
                        editorDelete(lines, editorWords);
                        dirty = true;
                    }
                    case "write", "w" -> {
                        if (editorWords.size() != 1) {
                            throw new UsageException("write takes no arguments");
                        }
                        writeEditorFile(file, lines);
                        dirty = false;
                        output.println(lines.size() + " lines written");
                    }
                    case "writequit", "wq" -> {
                        if (editorWords.size() != 1) {
                            throw new UsageException("writequit takes no arguments");
                        }
                        writeEditorFile(file, lines);
                        output.println(lines.size() + " lines written");
                        return 0;
                    }
                    case "quit", "q" -> {
                        if (editorWords.size() != 1) {
                            throw new UsageException("quit takes no arguments; use quit! to discard");
                        }
                        if (dirty) {
                            output.println("editor: unsaved changes; use write, writequit, or quit!");
                        } else {
                            return 0;
                        }
                    }
                    case "quit!", "q!" -> {
                        if (editorWords.size() != 1) {
                            throw new UsageException("quit! takes no arguments");
                        }
                        return 0;
                    }
                    case "help", "h" -> printEditorHelp();
                    default -> output.println("editor: unknown command; type help");
                }
            } catch (UsageException exception) {
                output.println("editor: " + exception.getMessage());
            }
        }
    }

    private int wc(List<String> arguments) throws UsageException, IOException {
        boolean showLines = false;
        boolean showWords = false;
        boolean showBytes = false;
        List<String> operands = new ArrayList<>();
        boolean options = true;
        for (String argument : arguments) {
            if (options && "--".equals(argument)) {
                options = false;
            } else if (options && argument.startsWith("-") && argument.length() > 1) {
                for (int index = 1; index < argument.length(); index++) {
                    char flag = argument.charAt(index);
                    if (flag == 'l') {
                        showLines = true;
                    } else if (flag == 'w') {
                        showWords = true;
                    } else if (flag == 'c') {
                        showBytes = true;
                    } else {
                        throw new UsageException("usage: wc [-lwc] file ...");
                    }
                }
            } else {
                operands.add(argument);
            }
        }
        if (operands.isEmpty()) {
            throw new UsageException("usage: wc [-lwc] file ...");
        }
        if (!showLines && !showWords && !showBytes) {
            showLines = showWords = showBytes = true;
        }

        long totalLines = 0;
        long totalWords = 0;
        long totalBytes = 0;
        for (String operand : operands) {
            checkCommandInterrupted();
            Path file = paths.resolveExisting(cwd, operand);
            requireRegularFile(file);
            TextCounts counts = countText(file, showLines || showWords);
            long bytes = Files.size(file);
            printCounts(showLines, showWords, showBytes,
                    counts.lines, counts.words, bytes, paths.display(file));
            totalLines += counts.lines;
            totalWords += counts.words;
            totalBytes += bytes;
        }
        if (operands.size() > 1) {
            printCounts(showLines, showWords, showBytes,
                    totalLines, totalWords, totalBytes, "total");
        }
        return 0;
    }

    private int tree(List<String> arguments) throws UsageException, IOException {
        String operand = ".";
        int maxDepth = Integer.MAX_VALUE;
        int index = 0;
        if (index < arguments.size() && !arguments.get(index).startsWith("-")) {
            operand = arguments.get(index++);
        }
        while (index < arguments.size()) {
            String option = arguments.get(index++);
            if (!"-L".equals(option) || index >= arguments.size()) {
                throw new UsageException("usage: tree [path] [-L depth]");
            }
            maxDepth = parseNonNegativeInt(arguments.get(index++), "depth");
        }
        Path start = paths.resolveExisting(cwd, operand);
        if (!Files.isDirectory(start, NO_FOLLOW)) {
            output.println(escapeDisplay(start.getFileName().toString()));
            return 0;
        }
        scanTreeForSymlinks(start, maxDepth);
        output.println(paths.display(start));
        int[] entries = {0};
        printTree(start, "", 0, maxDepth, entries);
        output.println(entries[0] + " entries");
        return 0;
    }

    private int stat(List<String> arguments) throws UsageException, IOException {
        if (arguments.isEmpty()) {
            throw new UsageException("usage: stat path ...");
        }
        for (int index = 0; index < arguments.size(); index++) {
            checkCommandInterrupted();
            Path target = paths.resolveExisting(cwd, arguments.get(index));
            BasicFileAttributes attributes = Files.readAttributes(
                    target, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (index > 0) {
                output.println();
            }
            output.println("File: " + paths.display(target));
            output.println("Type: " + fileType(attributes));
            output.println("Size: " + attributes.size() + " bytes");
            output.println("Modified: " + attributes.lastModifiedTime());
            output.println("Created: " + attributes.creationTime());
            output.println("File key: " + String.valueOf(attributes.fileKey()));
        }
        return 0;
    }

    private int du(List<String> arguments) throws UsageException, IOException {
        boolean human = false;
        List<String> operands = new ArrayList<>();
        for (String argument : arguments) {
            if ("-h".equals(argument)) {
                human = true;
            } else if (argument.startsWith("-")) {
                throw new UsageException("usage: du [-h] [path ...]");
            } else {
                operands.add(argument);
            }
        }
        if (operands.isEmpty()) {
            operands.add(".");
        }
        for (String operand : operands) {
            checkCommandInterrupted();
            Path target = paths.resolveExisting(cwd, operand);
            long bytes = diskUsage(target);
            output.println((human ? humanBytes(bytes) : Long.toString(bytes))
                    + "\t" + paths.display(target));
        }
        return 0;
    }

    private int df(List<String> arguments) throws UsageException, IOException {
        boolean human = false;
        String operand = ".";
        boolean operandSeen = false;
        for (String argument : arguments) {
            if ("-h".equals(argument)) {
                human = true;
            } else if (argument.startsWith("-")) {
                throw new UsageException("usage: df [-h] [path]");
            } else if (operandSeen) {
                throw new UsageException("usage: df [-h] [path]");
            } else {
                operand = argument;
                operandSeen = true;
            }
        }
        Path target = paths.resolveExisting(cwd, operand);
        FileStore store = Files.getFileStore(target);
        long total = store.getTotalSpace();
        long usable = store.getUsableSpace();
        long used = Math.max(0L, total - store.getUnallocatedSpace());
        output.println("Filesystem\tTotal\tUsed\tAvailable\tPath");
        output.println(escapeDisplay(store.name()) + "\t"
                + formatBytes(total, human) + "\t"
                + formatBytes(used, human) + "\t"
                + formatBytes(usable, human) + "\t"
                + paths.display(target));
        return 0;
    }

    private int sha256sum(List<String> arguments) throws UsageException, IOException {
        if (arguments.isEmpty()) {
            throw new UsageException("usage: sha256sum file ...");
        }
        for (String argument : arguments) {
            checkCommandInterrupted();
            Path file = paths.resolveExisting(cwd, argument);
            requireRegularFile(file);
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IOException("SHA-256 is unavailable", impossible);
            }
            try (InputStream stream = openInput(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) >= 0) {
                    checkCommandInterrupted();
                    digest.update(buffer, 0, count);
                }
            }
            output.println(hex(digest.digest()) + "  " + paths.display(file));
        }
        return 0;
    }

    private int base64(List<String> arguments) throws UsageException, IOException {
        boolean decode = false;
        boolean force = false;
        List<String> operands = new ArrayList<>();
        for (String argument : arguments) {
            if ("-d".equals(argument) || "--decode".equals(argument)) {
                decode = true;
            } else if ("-f".equals(argument)) {
                force = true;
            } else if (argument.startsWith("-")) {
                throw new UsageException(base64Usage());
            } else {
                operands.add(argument);
            }
        }
        if ((!decode && operands.size() != 1)
                || (decode && (operands.isEmpty() || operands.size() > 2))) {
            throw new UsageException(base64Usage());
        }

        Path inputFile = paths.resolveExisting(cwd, operands.get(0));
        requireRegularFile(inputFile);
        if (!decode) {
            encodeBase64(inputFile);
            return 0;
        }
        if (operands.size() == 1) {
            decodeBase64ToText(inputFile);
        } else {
            Path destination = paths.resolveForCreate(cwd, operands.get(1));
            rejectRootMutation(destination, "replace");
            decodeBase64ToFile(inputFile, destination, force);
        }
        return 0;
    }

    private int date(List<String> arguments) throws UsageException {
        requireNoArguments(arguments, "usage: date");
        output.println(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now()));
        return 0;
    }

    private int echo(List<String> arguments) {
        boolean newline = true;
        int firstValue = 0;
        if (!arguments.isEmpty() && "-n".equals(arguments.get(0))) {
            newline = false;
            firstValue = 1;
        }
        String value = String.join(" ", arguments.subList(firstValue, arguments.size()));
        if (newline) {
            output.println(value);
        } else {
            output.print(value);
            output.flush();
        }
        return 0;
    }

    private int clear(List<String> arguments) throws UsageException {
        requireNoArguments(arguments, "usage: clear");
        if (interactive) {
            output.print("\u001B[2J\u001B[H");
        }
        return 0;
    }

    private int whoami(List<String> arguments) throws UsageException {
        requireNoArguments(arguments, "usage: whoami");
        output.println(username);
        return 0;
    }

    private int help(List<String> arguments) throws UsageException {
        requireNoArguments(arguments, "usage: help");
        output.println("PocketSSH confined Java shell");
        output.println("  pwd  cd  ls [-la]  mkdir [-p]  rm [-rf]  cp [-rf]  mv [-f]");
        output.println("  touch  cat  head [-n N]  tail [-n N]");
        output.println("  find [path] [-name glob] [-type f|d] [-maxdepth N]");
        output.println("  grep [-inr] literal file ...  less file  vim file");
        output.println("  wc [-lwc]  tree [path] [-L N]  stat  du [-h]  df [-h]");
        output.println("  sha256sum  base64 [-d] [-f] input [output]  date  echo [-n]  clear");
        output.println("  whoami  help  exit [status]");
        output.println("Paths are rooted at /; symlinks and escapes above / are blocked.");
        output.println("No pipes, redirects, glob expansion, substitution, or native commands.");
        output.println("less is forward-only; vim is a labeled confined line editor.");
        return 0;
    }

    private int exit(List<String> arguments) throws UsageException {
        if (arguments.size() > 1) {
            throw new UsageException("usage: exit [status]");
        }
        int status = lastStatus;
        if (!arguments.isEmpty()) {
            status = parseNonNegativeInt(arguments.get(0), "status");
            if (status > 255) {
                throw new UsageException("exit: status must be between 0 and 255");
            }
        }
        exitRequested = true;
        requestedExitStatus = status;
        return status;
    }

    private List<Path> listDirectory(Path directory, boolean showAll) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                paths.ensureInside(entry);
                String name = entry.getFileName().toString();
                if (showAll || !name.startsWith(".")) {
                    entries.add(entry);
                }
            }
        }
        entries.sort(Comparator.comparing(
                entry -> entry.getFileName().toString(), String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    private void printListEntry(Path entry, boolean longFormat) throws IOException {
        boolean symbolicLink = Files.isSymbolicLink(entry);
        String name = escapeDisplay(entry.getFileName() == null
                ? paths.display(entry)
                : entry.getFileName().toString());
        if (!longFormat) {
            output.println(symbolicLink ? name + " [blocked symlink]" : name);
            return;
        }
        BasicFileAttributes attributes = Files.readAttributes(
                entry, BasicFileAttributes.class, NOFOLLOW_LINKS);
        char type = symbolicLink ? '!'
                : attributes.isDirectory() ? 'd'
                : attributes.isRegularFile() ? '-'
                : '?';
        output.printf(Locale.ROOT, "%c %12d %s %s%s%n",
                type,
                attributes.size(),
                attributes.lastModifiedTime(),
                name,
                symbolicLink ? " [blocked symlink]" : "");
    }

    private void createDirectories(Path target) throws IOException {
        paths.ensureInside(target);
        Path relative = paths.root().relativize(target);
        Path cursor = paths.root();
        for (Path component : relative) {
            cursor = cursor.resolve(component);
            if (Files.exists(cursor, NO_FOLLOW)) {
                paths.ensureNoSymlinks(cursor);
                if (!Files.isDirectory(cursor, NO_FOLLOW)) {
                    throw new IOException(paths.display(cursor) + ": not a directory");
                }
            } else {
                Files.createDirectory(cursor);
                paths.ensureNoSymlinks(cursor);
            }
        }
    }

    private void deleteTree(Path target) throws IOException {
        List<Path> deletionOrder = new ArrayList<>();
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(
                    Path directory, BasicFileAttributes attributes) throws IOException {
                verifyVisitedPath(directory, attributes);
                addBounded(deletionOrder, directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                verifyVisitedPath(file, attributes);
                addBounded(deletionOrder, file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exception)
                    throws IOException {
                throw exception;
            }
        });
        Collections.reverse(deletionOrder);
        for (Path path : deletionOrder) {
            Files.delete(path);
        }
    }

    private Path destinationFor(Path source, String operand) throws IOException {
        Path destination = paths.resolveForCreate(cwd, operand);
        if (Files.isDirectory(destination, NO_FOLLOW)) {
            Path name = source.getFileName();
            if (name == null) {
                throw new IOException("the selected root cannot be used as a source");
            }
            destination = paths.resolveChild(destination, name);
        }
        return destination;
    }

    private void copyTree(Path source, Path destination) throws IOException {
        requireExistingDirectory(destination.getParent());
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(
                    Path directory, BasicFileAttributes attributes) throws IOException {
                verifyVisitedPath(directory, attributes);
                Path relative = source.relativize(directory);
                Path targetDirectory = destination.resolve(relative).normalize();
                paths.ensureInside(targetDirectory);
                Files.createDirectory(targetDirectory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                verifyVisitedPath(file, attributes);
                Path relative = source.relativize(file);
                Path targetFile = destination.resolve(relative).normalize();
                paths.ensureInside(targetFile);
                copyFile(file, targetFile, false);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exception)
                    throws IOException {
                throw exception;
            }
        });
    }

    private void copyFile(Path source, Path destination, boolean replace) throws IOException {
        requireRegularFile(source);
        requireExistingDirectory(destination.getParent());
        if (Files.exists(destination, NO_FOLLOW)) {
            paths.ensureNoSymlinks(destination);
            if (Files.isDirectory(destination, NO_FOLLOW)) {
                throw new IOException(paths.display(destination) + ": is a directory");
            }
            if (!replace) {
                throw new FileAlreadyExistsException(paths.display(destination));
            }
        }

        Set<java.nio.file.OpenOption> writeOptions = new HashSet<>();
        writeOptions.add(WRITE);
        writeOptions.add(NOFOLLOW_LINKS);
        if (replace) {
            if (Files.exists(destination, NO_FOLLOW)) {
                writeOptions.add(TRUNCATE_EXISTING);
            } else {
                writeOptions.add(CREATE_NEW);
            }
        } else {
            writeOptions.add(CREATE_NEW);
        }

        try (SeekableByteChannel sourceChannel = openReadChannel(source);
             SeekableByteChannel destinationChannel =
                     Files.newByteChannel(destination, writeOptions)) {
            transfer(sourceChannel, destinationChannel);
        }
        paths.ensureNoSymlinks(destination);
        try {
            Files.setLastModifiedTime(destination, Files.getLastModifiedTime(source, NOFOLLOW_LINKS));
        } catch (UnsupportedOperationException ignored) {
            // Some document-backed filesystems do not support timestamps.
        }
    }

    private void rejectSameFile(Path source, Path destination) throws IOException {
        if (source.normalize().equals(destination.normalize())
                || (Files.exists(destination, NO_FOLLOW) && Files.isSameFile(source, destination))) {
            throw new IOException("source and destination are the same file");
        }
    }

    private LineCommandArguments parseLineCommand(List<String> arguments, String command)
            throws UsageException {
        int lines = DEFAULT_HEAD_LINES;
        List<String> files = new ArrayList<>();
        int index = 0;
        while (index < arguments.size()) {
            String argument = arguments.get(index++);
            if ("--".equals(argument)) {
                files.addAll(arguments.subList(index, arguments.size()));
                break;
            }
            if ("-n".equals(argument)) {
                if (index >= arguments.size()) {
                    throw new UsageException("usage: " + command + " [-n lines] file ...");
                }
                lines = parseNonNegativeInt(arguments.get(index++), "line count");
            } else if (argument.startsWith("-") && argument.length() > 1
                    && allDigits(argument.substring(1))) {
                lines = parseNonNegativeInt(argument.substring(1), "line count");
            } else if (argument.startsWith("-")) {
                throw new UsageException("usage: " + command + " [-n lines] file ...");
            } else {
                files.add(argument);
            }
        }
        if (files.isEmpty()) {
            throw new UsageException("usage: " + command + " [-n lines] file ...");
        }
        return new LineCommandArguments(lines, files);
    }

    private void printFileHeading(int index, Path file) throws IOException {
        if (index > 0) {
            output.println();
        }
        output.println("==> " + paths.display(file) + " <==");
    }

    private void maybePrintFound(
            Path path,
            boolean directory,
            String namePattern,
            Character type,
            int[] entries) throws IOException {
        entries[0]++;
        if (entries[0] > MAX_TREE_ENTRIES) {
            throw new IOException("find stopped after 100000 entries");
        }
        String name = path.getFileName() == null ? "/" : path.getFileName().toString();
        boolean nameMatches = namePattern == null || wildcardMatches(namePattern, name);
        boolean typeMatches = type == null || (type == 'd') == directory;
        if (nameMatches && typeMatches) {
            output.println(paths.display(path));
        }
    }

    private int grepFile(
            Path file,
            String needle,
            boolean ignoreCase,
            boolean lineNumbers,
            boolean printName) throws IOException {
        String requested = ignoreCase ? needle.toLowerCase(Locale.ROOT) : needle;
        int matches = 0;
        int lineNumber = 0;
        try (BufferedReader reader = openTextReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                String compared = ignoreCase ? line.toLowerCase(Locale.ROOT) : line;
                if (compared.contains(requested)) {
                    if (printName) {
                        output.print(paths.display(file) + ":");
                    }
                    if (lineNumbers) {
                        output.print(lineNumber + ":");
                    }
                    output.println(line);
                    matches++;
                }
            }
        }
        return matches;
    }

    private List<Path> regularFilesUnder(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(
                    Path directory, BasicFileAttributes attributes) throws IOException {
                verifyVisitedPath(directory, attributes);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                verifyVisitedPath(file, attributes);
                if (attributes.isRegularFile()) {
                    addBounded(files, file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private void editorView(List<String> lines, List<String> words) throws UsageException {
        if (words.size() > 3) {
            throw new UsageException("view [start [end]]");
        }
        if (lines.isEmpty()) {
            if (words.size() == 1) {
                output.println("[empty]");
                return;
            }
            throw new UsageException("view: file is empty");
        }
        int start = words.size() >= 2 ? parseEditorLine(words.get(1), lines.size()) : 1;
        int end = words.size() == 3 ? parseEditorLine(words.get(2), lines.size()) : lines.size();
        if (start > end) {
            throw new UsageException("view: start must not exceed end");
        }
        for (int line = start; line <= end && line <= lines.size(); line++) {
            output.printf(Locale.ROOT, "%6d  %s%n", line, lines.get(line - 1));
        }
    }

    private void editorAppend(List<String> lines, List<String> words)
            throws UsageException, IOException {
        if (words.size() > 2) {
            throw new UsageException("append [after-line]");
        }
        int after = words.size() == 2
                ? parseEditorInsertionLine(words.get(1), lines.size())
                : lines.size();
        output.println("Enter text; a single . line ends append mode.");
        List<String> inserted = new ArrayList<>();
        while (true) {
            String value = input.readLine();
            if (value == null) {
                throw new IOException("editor input closed during append");
            }
            if (".".equals(value)) {
                break;
            }
            if (lines.size() + inserted.size() >= MAX_EDITOR_LINES) {
                throw new IOException("editor limit of 100000 lines reached");
            }
            inserted.add(value);
        }
        lines.addAll(after, inserted);
    }

    private void editorReplace(List<String> lines, List<String> words) throws UsageException {
        if (words.size() < 3) {
            throw new UsageException("replace line text");
        }
        int line = parseEditorLine(words.get(1), lines.size());
        lines.set(line - 1, String.join(" ", words.subList(2, words.size())));
    }

    private void editorDelete(List<String> lines, List<String> words) throws UsageException {
        if (words.size() < 2 || words.size() > 3) {
            throw new UsageException("delete start [end]");
        }
        int start = parseEditorLine(words.get(1), lines.size());
        int end = words.size() == 3
                ? parseEditorLine(words.get(2), lines.size())
                : start;
        if (start > end) {
            throw new UsageException("delete: start must not exceed end");
        }
        lines.subList(start - 1, end).clear();
    }

    private int parseEditorLine(String value, int size) throws UsageException {
        int line = parseNonNegativeInt(value, "line");
        if (line < 1 || line > size) {
            throw new UsageException("line must be between 1 and " + size);
        }
        return line;
    }

    private int parseEditorInsertionLine(String value, int size) throws UsageException {
        int line = parseNonNegativeInt(value, "line");
        if (line > size) {
            throw new UsageException("append line must be between 0 and " + size);
        }
        return line;
    }

    private void writeEditorFile(Path destination, List<String> lines) throws IOException {
        paths.ensureNoSymlinks(destination);
        requireExistingDirectory(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".pocketssh-edit-", ".tmp");
        paths.ensureInside(temporary);
        paths.ensureNoSymlinks(temporary);
        boolean moved = false;
        try {
            try (SeekableByteChannel channel =
                         Files.newByteChannel(temporary, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS);
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                         Channels.newOutputStream(channel), StandardCharsets.UTF_8))) {
                for (String line : lines) {
                    writer.write(line);
                    writer.newLine();
                }
            }
            try {
                Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, destination, REPLACE_EXISTING);
            }
            moved = true;
            paths.ensureNoSymlinks(destination);
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private void printEditorHelp() {
        output.println("  view [start [end]]       show numbered lines");
        output.println("  append [after-line]      enter lines, ending with a single .");
        output.println("  replace line text        replace one line");
        output.println("  delete start [end]       delete a line range");
        output.println("  write | writequit        save, or save and quit");
        output.println("  quit | quit!             quit safely, or discard changes");
    }

    private TextCounts countText(Path file, boolean readText) throws IOException {
        if (!readText) {
            return new TextCounts(0, 0);
        }
        long lines = 0;
        long words = 0;
        boolean inWord = false;
        try (BufferedReader reader = openTextReader(file)) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) >= 0) {
                for (int index = 0; index < count; index++) {
                    char value = buffer[index];
                    if (value == '\n') {
                        lines++;
                    }
                    if (Character.isWhitespace(value)) {
                        inWord = false;
                    } else if (!inWord) {
                        words++;
                        inWord = true;
                    }
                }
            }
        }
        return new TextCounts(lines, words);
    }

    private void printCounts(
            boolean showLines,
            boolean showWords,
            boolean showBytes,
            long lines,
            long words,
            long bytes,
            String label) {
        StringBuilder value = new StringBuilder();
        if (showLines) {
            value.append(String.format(Locale.ROOT, "%10d", lines));
        }
        if (showWords) {
            value.append(String.format(Locale.ROOT, "%10d", words));
        }
        if (showBytes) {
            value.append(String.format(Locale.ROOT, "%10d", bytes));
        }
        value.append(' ').append(label);
        output.println(value);
    }

    private void printTree(
            Path directory,
            String prefix,
            int depth,
            int maxDepth,
            int[] entries) throws IOException {
        if (depth >= maxDepth) {
            return;
        }
        List<Path> children = listDirectory(directory, true);
        for (int index = 0; index < children.size(); index++) {
            Path child = children.get(index);
            if (Files.isSymbolicLink(child)) {
                throw new IOException("symbolic links are blocked: " + paths.display(child));
            }
            paths.ensureNoSymlinks(child);
            entries[0]++;
            if (entries[0] > MAX_TREE_ENTRIES) {
                throw new IOException("tree stopped after 100000 entries");
            }
            boolean last = index == children.size() - 1;
            output.println(prefix + (last ? "`-- " : "|-- ")
                    + escapeDisplay(child.getFileName().toString()));
            if (Files.isDirectory(child, NO_FOLLOW)) {
                printTree(child, prefix + (last ? "    " : "|   "),
                        depth + 1, maxDepth, entries);
            }
        }
    }

    private long diskUsage(Path target) throws IOException {
        if (!Files.isDirectory(target, NO_FOLLOW)) {
            requireRegularFile(target);
            return Files.size(target);
        }
        scanTreeForSymlinks(target, Integer.MAX_VALUE);
        final long[] bytes = {0};
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                    throws IOException {
                verifyVisitedPath(file, attributes);
                if (attributes.isRegularFile()) {
                    bytes[0] = Math.addExact(bytes[0], attributes.size());
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return bytes[0];
    }

    private void encodeBase64(Path file) throws IOException {
        OutputStream asciiSink = new OutputStream() {
            @Override
            public void write(int value) {
                output.write(value);
            }

            @Override
            public void write(byte[] values, int offset, int length) {
                output.write(new String(values, offset, length, StandardCharsets.US_ASCII));
            }

            @Override
            public void flush() {
                output.flush();
            }

            @Override
            public void close() {
                output.flush();
            }
        };
        try (InputStream source = openInput(file);
             OutputStream encoded = Base64.getMimeEncoder(76, new byte[]{'\n'}).wrap(asciiSink)) {
            copyStream(source, encoded);
        }
        output.println();
    }

    private void decodeBase64ToText(Path file) throws IOException {
        try (InputStream source = Base64.getMimeDecoder().wrap(openInput(file));
             InputStreamReader reader = new InputStreamReader(
                     source,
                     StandardCharsets.UTF_8.newDecoder()
                             .onMalformedInput(CodingErrorAction.REPORT)
                             .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) >= 0) {
                output.write(buffer, 0, count);
            }
        } catch (CharacterCodingException exception) {
            throw new IOException(
                    "decoded data is not UTF-8 text; provide an output file for binary data",
                    exception);
        } catch (IllegalArgumentException exception) {
            throw new IOException("invalid base64 input", exception);
        }
    }

    private void decodeBase64ToFile(Path source, Path destination, boolean force)
            throws IOException {
        requireExistingDirectory(destination.getParent());
        if (Files.exists(destination, NO_FOLLOW)) {
            paths.ensureNoSymlinks(destination);
            if (!force) {
                throw new FileAlreadyExistsException(paths.display(destination));
            }
            if (Files.isDirectory(destination, NO_FOLLOW)) {
                throw new IOException(paths.display(destination) + ": is a directory");
            }
        }
        Path temporary = Files.createTempFile(destination.getParent(), ".pocketssh-b64-", ".tmp");
        paths.ensureInside(temporary);
        paths.ensureNoSymlinks(temporary);
        boolean moved = false;
        try {
            try (InputStream decoded = Base64.getMimeDecoder().wrap(openInput(source));
                 SeekableByteChannel channel =
                         Files.newByteChannel(temporary, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS);
                 OutputStream target = Channels.newOutputStream(channel)) {
                copyStream(decoded, target);
            } catch (IllegalArgumentException exception) {
                throw new IOException("invalid base64 input", exception);
            }
            try {
                if (force) {
                    Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING);
                } else {
                    Files.move(temporary, destination, ATOMIC_MOVE);
                }
            } catch (AtomicMoveNotSupportedException exception) {
                if (force) {
                    Files.move(temporary, destination, REPLACE_EXISTING);
                } else {
                    Files.move(temporary, destination);
                }
            }
            moved = true;
            paths.ensureNoSymlinks(destination);
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private BufferedReader openTextReader(Path file) throws IOException {
        return new BufferedReader(new InputStreamReader(openInput(file), StandardCharsets.UTF_8));
    }

    private InputStream openInput(Path file) throws IOException {
        return Channels.newInputStream(openReadChannel(file));
    }

    private SeekableByteChannel openReadChannel(Path file) throws IOException {
        paths.ensureNoSymlinks(file);
        requireRegularFile(file);
        return Files.newByteChannel(file, READ, NOFOLLOW_LINKS);
    }

    private void requireRegularFile(Path file) throws IOException {
        paths.ensureNoSymlinks(file);
        BasicFileAttributes attributes = Files.readAttributes(
                file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) {
            throw new IOException("symbolic links are blocked: " + paths.display(file));
        }
        if (!attributes.isRegularFile()) {
            throw new IOException(paths.display(file) + ": not a regular file");
        }
    }

    private void requireExistingDirectory(Path directory) throws IOException {
        if (directory == null) {
            throw new IOException("missing parent directory");
        }
        paths.ensureNoSymlinks(directory);
        if (!Files.isDirectory(directory, NO_FOLLOW)) {
            throw new IOException(paths.display(directory) + ": parent is not a directory");
        }
    }

    private void rejectRootMutation(Path path, String operation) throws IOException {
        if (path.normalize().equals(paths.root())) {
            throw new IOException("refusing to " + operation + " the selected root");
        }
    }

    private void scanTreeForSymlinks(Path root, int maxDepth) throws IOException {
        final int[] entries = {0};
        Files.walkFileTree(
                root,
                EnumSet.noneOf(FileVisitOption.class),
                maxDepth,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                            Path directory, BasicFileAttributes attributes) throws IOException {
                        verifyVisitedPath(directory, attributes);
                        checkTreeLimit(entries);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(
                            Path file, BasicFileAttributes attributes) throws IOException {
                        verifyVisitedPath(file, attributes);
                        checkTreeLimit(entries);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exception)
                            throws IOException {
                        throw exception;
                    }
                });
    }

    private void verifyVisitedPath(Path path, BasicFileAttributes attributes) throws IOException {
        paths.ensureInside(path);
        if (attributes.isSymbolicLink() || Files.isSymbolicLink(path)) {
            throw new IOException("symbolic links are blocked: " + paths.display(path));
        }
        paths.ensureNoSymlinks(path);
    }

    private void checkTreeLimit(int[] entries) throws IOException {
        checkCommandInterrupted();
        entries[0]++;
        if (entries[0] > MAX_TREE_ENTRIES) {
            throw new IOException("operation stopped after 100000 entries");
        }
    }

    private <T> void addBounded(List<T> values, T value) throws IOException {
        checkCommandInterrupted();
        if (values.size() >= MAX_TREE_ENTRIES) {
            throw new IOException("operation stopped after 100000 entries");
        }
        values.add(value);
    }

    private static void transfer(SeekableByteChannel source, SeekableByteChannel destination)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        while (source.read(buffer) >= 0) {
            checkCommandInterrupted();
            buffer.flip();
            while (buffer.hasRemaining()) {
                checkCommandInterrupted();
                destination.write(buffer);
            }
            buffer.clear();
        }
    }

    private static void copyStream(InputStream source, OutputStream destination)
            throws IOException {
        byte[] buffer = new byte[8192];
        int count;
        while ((count = source.read(buffer)) >= 0) {
            checkCommandInterrupted();
            destination.write(buffer, 0, count);
        }
    }

    private static void checkCommandInterrupted() throws TerminalInterruptException {
        if (Thread.currentThread().isInterrupted()) {
            throw new TerminalInterruptException();
        }
    }

    private static boolean wildcardMatches(String pattern, String value) {
        int patternIndex = 0;
        int valueIndex = 0;
        int star = -1;
        int retryValue = -1;
        while (valueIndex < value.length()) {
            if (patternIndex < pattern.length()
                    && (pattern.charAt(patternIndex) == '?'
                    || pattern.charAt(patternIndex) == value.charAt(valueIndex))) {
                patternIndex++;
                valueIndex++;
            } else if (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
                star = patternIndex++;
                retryValue = valueIndex;
            } else if (star >= 0) {
                patternIndex = star + 1;
                valueIndex = ++retryValue;
            } else {
                return false;
            }
        }
        while (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
            patternIndex++;
        }
        return patternIndex == pattern.length();
    }

    private static String escapeDisplay(String value) {
        StringBuilder safe = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isISOControl(character)) {
                safe.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
            } else {
                safe.append(character);
            }
        }
        return safe.toString();
    }

    private static String fileType(BasicFileAttributes attributes) {
        if (attributes.isDirectory()) {
            return "directory";
        }
        if (attributes.isRegularFile()) {
            return "regular file";
        }
        if (attributes.isSymbolicLink()) {
            return "blocked symbolic link";
        }
        return "other";
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB", "PiB"};
        double value = bytes;
        int unit = -1;
        do {
            value /= 1024.0;
            unit++;
        } while (value >= 1024.0 && unit < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }

    private static String formatBytes(long bytes, boolean human) {
        return human ? humanBytes(bytes) : Long.toString(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte current : bytes) {
            value.append(String.format(Locale.ROOT, "%02x", current & 0xff));
        }
        return value.toString();
    }

    private static String validateUsername(String value) {
        Objects.requireNonNull(value, "username");
        if (value.isBlank()) {
            throw new IllegalArgumentException("username cannot be empty");
        }
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) {
                throw new IllegalArgumentException("username cannot contain control characters");
            }
        }
        return value;
    }

    private void error(String command, String message) {
        output.println(command + ": " + message);
    }

    private static void requireNoArguments(List<String> arguments, String usage)
            throws UsageException {
        if (!arguments.isEmpty()) {
            throw new UsageException(usage);
        }
    }

    private static int parseNonNegativeInt(String value, String label) throws UsageException {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 0) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new UsageException(label + " must be a non-negative integer");
        }
    }

    private static boolean allDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isDigit(value.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    private static String findUsage() {
        return "usage: find [path] [-name glob] [-type f|d] [-maxdepth depth]";
    }

    private static String grepUsage() {
        return "usage: grep [-inr] literal file ...";
    }

    private static String base64Usage() {
        return "usage: base64 input | base64 -d input [output] [-f]";
    }

    public static final class ExecutionResult {
        private final int status;
        private final boolean exitRequested;

        ExecutionResult(int status, boolean exitRequested) {
            this.status = status;
            this.exitRequested = exitRequested;
        }

        public int status() {
            return status;
        }

        public boolean exitRequested() {
            return exitRequested;
        }
    }

    private static final class UsageException extends Exception {
        UsageException(String message) {
            super(message);
        }
    }

    private static final class LineCommandArguments {
        final int lines;
        final List<String> files;

        LineCommandArguments(int lines, List<String> files) {
            this.lines = lines;
            this.files = List.copyOf(files);
        }
    }

    private static final class TextCounts {
        final long lines;
        final long words;

        TextCounts(long lines, long words) {
            this.lines = lines;
            this.words = words;
        }
    }
}
