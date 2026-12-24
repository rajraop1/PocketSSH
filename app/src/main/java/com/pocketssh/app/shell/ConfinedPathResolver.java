package com.pocketssh.app.shell;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;

/** Central path-confinement policy shared by every shell command. */
final class ConfinedPathResolver {
    private static final LinkOption[] NO_FOLLOW = {LinkOption.NOFOLLOW_LINKS};

    private final Path root;
    private final FileSystem fileSystem;

    ConfinedPathResolver(FileSystem fileSystem) throws IOException {
        this(Objects.requireNonNull(fileSystem, "fileSystem").getPath("/"));
    }

    ConfinedPathResolver(Path requestedRoot) throws IOException {
        Objects.requireNonNull(requestedRoot, "requestedRoot");
        if (Files.isSymbolicLink(requestedRoot)) {
            throw new ConfinedPathException("the selected root cannot be a symbolic link");
        }

        Path absolute = requestedRoot.isAbsolute()
                ? requestedRoot.normalize()
                : requestedRoot.toAbsolutePath().normalize();
        Path canonical = absolute.toRealPath();
        if (Files.isSymbolicLink(canonical)) {
            throw new ConfinedPathException("the selected root cannot be a symbolic link");
        }
        if (!Files.isDirectory(canonical, NO_FOLLOW)) {
            throw new ConfinedPathException("the selected root is not a directory");
        }

        root = canonical;
        fileSystem = canonical.getFileSystem();
    }

    Path root() {
        return root;
    }

    Path resolveExisting(Path cwd, String userPath) throws IOException {
        Path candidate = resolve(cwd, userPath);
        ensureNoSymlinks(candidate);
        if (!Files.exists(candidate, NO_FOLLOW)) {
            throw new NoSuchFileException(display(candidate));
        }
        return candidate;
    }

    Path resolveForCreate(Path cwd, String userPath) throws IOException {
        Path candidate = resolve(cwd, userPath);
        ensureNoSymlinks(candidate);
        return candidate;
    }

    Path resolveChild(Path directory, Path fileName) throws IOException {
        Objects.requireNonNull(fileName, "fileName");
        if (fileName.getNameCount() != 1 || fileName.isAbsolute()) {
            throw new ConfinedPathException("invalid child name");
        }
        Path candidate = directory.resolve(fileName).normalize();
        ensureInside(candidate);
        ensureNoSymlinks(candidate);
        return candidate;
    }

    void ensureInside(Path candidate) throws ConfinedPathException {
        Objects.requireNonNull(candidate, "candidate");
        if (candidate.getFileSystem() != fileSystem) {
            throw new ConfinedPathException("path belongs to a different filesystem");
        }
        Path normalized = candidate.normalize();
        if (!normalized.isAbsolute() || !normalized.startsWith(root)) {
            throw new ConfinedPathException("path escapes the selected root");
        }
    }

    void ensureNoSymlinks(Path candidate) throws IOException {
        ensureInside(candidate);
        verifyRoot();

        Path relative = root.relativize(candidate.normalize());
        Path cursor = root;
        for (Path component : relative) {
            cursor = cursor.resolve(component);
            if (Files.isSymbolicLink(cursor)) {
                throw new ConfinedPathException(
                        "symbolic links are blocked: " + display(cursor));
            }
            if (!Files.exists(cursor, NO_FOLLOW)) {
                // Descendants cannot exist when an ancestor is absent. The caller
                // may be resolving a path that it intends to create.
                break;
            }
        }
    }

    String display(Path path) throws ConfinedPathException {
        ensureInside(path);
        Path relative = root.relativize(path.normalize());
        if (relative.toString().isEmpty()) {
            return "/";
        }

        StringBuilder result = new StringBuilder("/");
        boolean first = true;
        for (Path component : relative) {
            if (!first) {
                result.append('/');
            }
            result.append(component);
            first = false;
        }
        return result.toString();
    }

    private Path resolve(Path cwd, String userPath) throws IOException {
        Objects.requireNonNull(cwd, "cwd");
        Objects.requireNonNull(userPath, "userPath");
        if (userPath.indexOf('\0') >= 0) {
            throw new ConfinedPathException("NUL characters are not allowed in paths");
        }
        ensureInside(cwd);
        ensureNoSymlinks(cwd);

        final Path parsed;
        try {
            parsed = fileSystem.getPath(userPath.isEmpty() ? "." : userPath);
        } catch (InvalidPathException exception) {
            throw new ConfinedPathException("invalid path: " + userPath, exception);
        }

        Path baseRelative = parsed.isAbsolute()
                ? fileSystem.getPath("")
                : root.relativize(cwd.normalize());
        Path parsedRelative;
        if (parsed.isAbsolute()) {
            parsedRelative = parsed.getNameCount() == 0
                    ? fileSystem.getPath("")
                    : parsed.subpath(0, parsed.getNameCount());
        } else {
            parsedRelative = parsed;
        }

        Path relative = baseRelative.resolve(parsedRelative).normalize();
        if (relative.isAbsolute() || startsWithParent(relative)) {
            throw new ConfinedPathException("path traversal outside the selected root is blocked");
        }

        Path candidate = root.resolve(relative).normalize();
        ensureInside(candidate);
        return candidate;
    }

    private boolean startsWithParent(Path relative) {
        return relative.getNameCount() > 0 && "..".equals(relative.getName(0).toString());
    }

    private void verifyRoot() throws IOException {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, NO_FOLLOW)) {
            throw new ConfinedPathException("the selected root is no longer available");
        }
    }

    static final class ConfinedPathException extends IOException {
        ConfinedPathException(String message) {
            super(message);
        }

        ConfinedPathException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
