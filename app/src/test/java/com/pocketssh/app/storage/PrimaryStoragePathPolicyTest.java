package com.pocketssh.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PrimaryStoragePathPolicyTest {
    @Test
    public void resolvesRootDownloadAndNestedFolders() throws Exception {
        Path root = Files.createTempDirectory("pocketssh-primary-");
        try {
            assertEquals(root.toFile().getCanonicalFile(),
                    PrimaryStoragePathPolicy.resolve(root.toFile(), ""));
            assertEquals(root.resolve("Download").toFile().getCanonicalFile(),
                    PrimaryStoragePathPolicy.resolve(root.toFile(), "Download"));
            assertEquals(root.resolve("Pictures/Trips").toFile().getCanonicalFile(),
                    PrimaryStoragePathPolicy.resolve(root.toFile(), "Pictures/Trips"));
            assertEquals("", PrimaryStoragePathPolicy.canonicalRelative(root.toFile(), ""));
            assertEquals("Download",
                    PrimaryStoragePathPolicy.canonicalRelative(root.toFile(), "Download"));
        } finally {
            Files.deleteIfExists(root);
        }
    }

    @Test
    public void rejectsMalformedAndPrivatePaths() throws Exception {
        Path root = Files.createTempDirectory("pocketssh-primary-");
        try {
            for (String value : new String[] {
                    "/", "/Download", "../outside", "a/../outside", "a/./b", "a//b",
                    "a/", "a\\b", "bad\0name", "Android/data", "Android/data/app",
                    "android/OBB", "Android/obb/app"
            }) {
                expectRejected(root.toFile(), value);
            }
        } finally {
            Files.deleteIfExists(root);
        }
    }

    @Test
    public void rejectsLinuxRootAsPrimaryRoot() {
        expectRejected(new File(File.separator), "");
    }

    @Test
    public void rejectsSymlinkEscape() throws Exception {
        Path parent = Files.createTempDirectory("pocketssh-policy-");
        Path root = Files.createDirectory(parent.resolve("primary"));
        Path outside = Files.createDirectory(parent.resolve("outside"));
        try {
            try {
                Files.createSymbolicLink(root.resolve("escape"), outside);
            } catch (UnsupportedOperationException exception) {
                return;
            }
            expectRejected(root.toFile(), "escape");
        } finally {
            Files.deleteIfExists(root.resolve("escape"));
            Files.deleteIfExists(outside);
            Files.deleteIfExists(root);
            Files.deleteIfExists(parent);
        }
    }

    @Test
    public void normalizesAnInternalSymlinkToItsCanonicalRelativePath() throws Exception {
        Path root = Files.createTempDirectory("pocketssh-primary-");
        Path actual = Files.createDirectory(root.resolve("actual"));
        Path link = root.resolve("link");
        try {
            try {
                Files.createSymbolicLink(link, actual);
            } catch (UnsupportedOperationException exception) {
                return;
            }
            assertEquals("actual",
                    PrimaryStoragePathPolicy.canonicalRelative(root.toFile(), "link"));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(actual);
            Files.deleteIfExists(root);
        }
    }

    private static void expectRejected(File root, String relativePath) {
        try {
            PrimaryStoragePathPolicy.resolve(root, relativePath);
            fail("Expected rejection for " + relativePath);
        } catch (PrimaryStoragePathPolicy.InvalidPathException expected) {
            assertTrue(expected.getMessage() != null && !expected.getMessage().isEmpty());
        }
    }
}
