package com.pocketssh.app.storage;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class StorageAccessPolicyTest {
    @Test
    public void androidEightAndTenUseLegacyRuntimePermissions() {
        assertTrue(StorageAccessPolicy.requiresLegacyRuntimePermission(26));
        assertTrue(StorageAccessPolicy.requiresLegacyRuntimePermission(29));
        assertFalse(StorageAccessPolicy.requiresAllFilesAccess(26, false));
        assertFalse(StorageAccessPolicy.requiresAllFilesAccess(29, false));
    }

    @Test
    public void androidElevenStartsAllFilesAccessPolicy() {
        assertFalse(StorageAccessPolicy.requiresLegacyRuntimePermission(30));
        assertTrue(StorageAccessPolicy.requiresAllFilesAccess(30, false));
        assertFalse(StorageAccessPolicy.requiresAllFilesAccess(30, true));
    }

    @Test
    public void androidSixteenUsesAllFilesAccessNotLegacyPermissions() {
        assertFalse(StorageAccessPolicy.requiresLegacyRuntimePermission(36));
        assertTrue(StorageAccessPolicy.requiresAllFilesAccess(36, false));
        assertFalse(StorageAccessPolicy.requiresAllFilesAccess(36, true));
    }
}
