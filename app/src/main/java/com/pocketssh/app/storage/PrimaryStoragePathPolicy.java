package com.pocketssh.app.storage;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Pure canonical-path policy for selections below Android's primary shared storage. */
final class PrimaryStoragePathPolicy {
    private PrimaryStoragePathPolicy() {
    }

    static File resolve(File configuredPrimaryRoot, String relativePath)
            throws InvalidPathException {
        if (configuredPrimaryRoot == null || relativePath == null) {
            throw new InvalidPathException("The selected folder path is missing.");
        }
        validateRelativePath(relativePath);

        final File primaryRoot;
        final File candidate;
        try {
            primaryRoot = configuredPrimaryRoot.getCanonicalFile();
            if (primaryRoot.getParentFile() == null) {
                throw new InvalidPathException(
                        "Android's protected filesystem root cannot be shared.");
            }
            candidate = relativePath.isEmpty()
                    ? primaryRoot
                    : new File(primaryRoot, relativePath).getCanonicalFile();
        } catch (IOException exception) {
            throw new InvalidPathException(
                    "PocketSSH could not resolve the selected folder path.", exception);
        }

        String primaryPrefix = primaryRoot.getPath() + File.separator;
        if (!candidate.equals(primaryRoot)
                && !candidate.getPath().startsWith(primaryPrefix)) {
            throw new InvalidPathException(
                    "The selected folder resolves outside primary shared storage.");
        }

        String canonicalRelative = candidate.equals(primaryRoot)
                ? ""
                : candidate.getPath().substring(primaryPrefix.length());
        rejectPrivateAndroidDirectory(canonicalRelative);
        return candidate;
    }

    /** Returns the normalized, canonical path relative to the configured primary root. */
    static String canonicalRelative(File configuredPrimaryRoot, String relativePath)
            throws InvalidPathException {
        File candidate = resolve(configuredPrimaryRoot, relativePath);
        final File primaryRoot;
        try {
            primaryRoot = configuredPrimaryRoot.getCanonicalFile();
        } catch (IOException exception) {
            throw new InvalidPathException(
                    "PocketSSH could not resolve the primary shared-storage path.", exception);
        }
        if (candidate.equals(primaryRoot)) {
            return "";
        }
        String primaryPrefix = primaryRoot.getPath() + File.separator;
        return candidate.getPath().substring(primaryPrefix.length());
    }

    static void validateRelativePath(String relativePath) throws InvalidPathException {
        if (relativePath == null
                || relativePath.indexOf('\0') >= 0
                || relativePath.indexOf('\\') >= 0
                || relativePath.startsWith("/")
                || new File(relativePath).isAbsolute()) {
            throw new InvalidPathException(
                    "The selected folder contains an invalid absolute path.");
        }
        if (!relativePath.isEmpty()) {
            String[] segments = relativePath.split("/", -1);
            for (String segment : segments) {
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                    throw new InvalidPathException(
                            "The selected folder contains an invalid path segment.");
                }
            }
        }
        rejectPrivateAndroidDirectory(relativePath);
    }

    private static void rejectPrivateAndroidDirectory(String relativePath)
            throws InvalidPathException {
        if (relativePath == null || relativePath.isEmpty()) {
            return;
        }
        String[] segments = relativePath.split("/", -1);
        if (segments.length < 2 || !"android".equals(segments[0].toLowerCase(Locale.US))) {
            return;
        }
        String second = segments[1].toLowerCase(Locale.US);
        if ("data".equals(second) || "obb".equals(second)) {
            throw new InvalidPathException(
                    "Android/data and Android/obb cannot be shared.");
        }
    }

    static final class InvalidPathException extends Exception {
        InvalidPathException(String message) {
            super(message);
        }

        InvalidPathException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
