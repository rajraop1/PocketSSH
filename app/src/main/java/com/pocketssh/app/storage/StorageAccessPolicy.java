package com.pocketssh.app.storage;

/** Version-independent storage permission policy used by the Android bridge and tests. */
final class StorageAccessPolicy {
    static final int ANDROID_10_API = 29;
    static final int ANDROID_11_API = 30;

    private StorageAccessPolicy() {
    }

    static boolean requiresLegacyRuntimePermission(int sdkInt) {
        return sdkInt <= ANDROID_10_API;
    }

    static boolean requiresAllFilesAccess(
            int sdkInt, boolean isExternalStorageManager) {
        return sdkInt >= ANDROID_11_API && !isExternalStorageManager;
    }
}
