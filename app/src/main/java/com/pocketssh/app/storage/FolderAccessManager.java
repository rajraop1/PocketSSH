package com.pocketssh.app.storage;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns PocketSSH's persisted primary-shared-storage folder selection.
 *
 * <p>Android 8 through 10 use legacy external-storage access. Android 11 and
 * newer require the user-controlled All files access special permission because
 * SAF tree grants do not provide native POSIX paths. Ordinary subfolders retain
 * a SAF grant, while explicit Internal storage and Download choices use direct
 * canonical paths after All files access is granted.
 * Every operation remains confined to the canonical directory returned by
 * {@link AccessResult#getRootDirectory()}.</p>
 */
public final class FolderAccessManager {
    private static final String EXTERNAL_STORAGE_AUTHORITY =
            "com.android.externalstorage.documents";
    private static final String PRIMARY_VOLUME_ID = "primary";
    private static final String PREFERENCES_NAME = "pocketssh_folder_access";
    private static final String KEY_TREE_URI = "selected_tree_uri";
    private static final String KEY_SELECTION_MODE = "selected_folder_mode";
    private static final String KEY_PRIMARY_RELATIVE_PATH = "selected_primary_relative_path";
    private static final String MODE_TREE = "tree";
    private static final String MODE_DIRECT_PRIMARY = "direct_primary";
    private static final Object SELECTION_LOCK = new Object();
    private static final Map<Uri, Integer> ACTIVE_TREE_LEASES = new HashMap<>();

    private FolderAccessManager() {
    }

    /** Creates the system directory-picker request with the grants PocketSSH needs. */
    public static Intent createDirectoryPickerIntent() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        return intent;
    }

    /**
     * Validates and persists a directory-picker result.
     *
     * <p>The URI is written to app preferences only after Android confirms that
     * both the read and write grants were persisted. Only a primary external
     * storage tree is accepted by this raw-path implementation.</p>
     *
     * @return the accepted tree URI
     * @throws SelectionException when the picker result cannot safely be used
     */
    public static Uri persistSelectedTree(Context context, Intent resultData)
            throws SelectionException {
        if (resultData == null || resultData.getData() == null) {
            throw new SelectionException("The directory picker did not return a folder.");
        }

        Context appContext = context.getApplicationContext();
        Uri treeUri = resultData.getData();
        resolvePrimaryTreePath(treeUri);

        int requiredFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        int returnedFlags = resultData.getFlags();
        if ((returnedFlags & requiredFlags) != requiredFlags) {
            throw new SelectionException(
                    "The selected folder did not provide both read and write access.");
        }
        if ((returnedFlags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0) {
            throw new SelectionException(
                    "The selected folder provider does not allow persistent access.");
        }

        synchronized (SELECTION_LOCK) {
            try {
                appContext.getContentResolver().takePersistableUriPermission(
                        treeUri, requiredFlags);
            } catch (SecurityException exception) {
                throw new SelectionException(
                        "Android refused persistent access to the selected folder.", exception);
            }

            if (!hasPersistedReadWritePermission(appContext, treeUri)) {
                releasePersistedPermissionQuietly(appContext, treeUri);
                throw new SelectionException(
                        "Android did not retain both read and write access to the folder.");
            }

            AccessResult candidateAccess = checkRawPathAccess(appContext, treeUri, true);
            if (!candidateAccess.isReady()) {
                releaseUnusedPersistedPermissionsLocked(appContext);
                throw new SelectionException(candidateAccess.getMessage());
            }

            boolean saved = preferences(appContext).edit()
                    .putString(KEY_SELECTION_MODE, MODE_TREE)
                    .putString(KEY_TREE_URI, treeUri.toString())
                    .remove(KEY_PRIMARY_RELATIVE_PATH)
                    .commit();
            if (!saved) {
                releaseUnusedPersistedPermissionsLocked(appContext);
                throw new SelectionException("PocketSSH could not save the selected folder.");
            }

            releaseUnusedPersistedPermissionsLocked(appContext);
        }
        return treeUri;
    }

    /**
     * Persists a direct primary-storage selection after canonical and write-access checks.
     * An empty relative path selects the primary shared-storage root.
     */
    public static File persistPrimaryRelativePath(Context context, String relativePath)
            throws SelectionException {
        Context appContext = context.getApplicationContext();
        File candidate = resolvePrimaryRelativePath(relativePath);
        final String canonicalRelativePath;
        try {
            canonicalRelativePath = PrimaryStoragePathPolicy.canonicalRelative(
                    Environment.getExternalStorageDirectory(), relativePath);
        } catch (PrimaryStoragePathPolicy.InvalidPathException exception) {
            throw new SelectionException(exception.getMessage(), exception);
        }
        synchronized (SELECTION_LOCK) {
            AccessResult candidateAccess = checkResolvedPathAccess(
                    appContext, null, candidate, false, true);
            if (!candidateAccess.isReady()) {
                throw new SelectionException(candidateAccess.getMessage());
            }
            boolean saved = preferences(appContext).edit()
                    .putString(KEY_SELECTION_MODE, MODE_DIRECT_PRIMARY)
                    .putString(KEY_PRIMARY_RELATIVE_PATH, canonicalRelativePath)
                    .remove(KEY_TREE_URI)
                    .commit();
            if (!saved) {
                throw new SelectionException("PocketSSH could not save the selected folder.");
            }
            releaseUnusedPersistedPermissionsLocked(appContext);
        }
        return candidate;
    }

    /** Returns the current SAF tree URI, or null for direct/no/corrupt selections. */
    public static Uri getSelectedTreeUri(Context context) {
        synchronized (SELECTION_LOCK) {
            try {
                StoredSelection selection = getSelectedFolderLocked(
                        context.getApplicationContext());
                return selection != null && selection.mode == SelectionMode.TREE
                        ? selection.treeUri
                        : null;
            } catch (SelectionException exception) {
                return null;
            }
        }
    }

    private static Uri getSelectedTreeUriLocked(Context context) {
        try {
            StoredSelection selection = getSelectedFolderLocked(context);
            if (selection == null || selection.mode != SelectionMode.TREE) {
                return null;
            }
            return selection.treeUri;
        } catch (SelectionException exception) {
            return null;
        }
    }

    /** Returns true for either a direct-path or SAF-tree selection, including a damaged one. */
    public static boolean hasSelectedFolder(Context context) {
        synchronized (SELECTION_LOCK) {
            SharedPreferences selected = preferences(context.getApplicationContext());
            return selected.contains(KEY_SELECTION_MODE)
                    || selected.contains(KEY_TREE_URI)
                    || selected.contains(KEY_PRIMARY_RELATIVE_PATH);
        }
    }

    /** A short persisted-selection label that remains useful while a permission is missing. */
    public static String getSelectedFolderLabel(Context context) {
        synchronized (SELECTION_LOCK) {
            try {
                StoredSelection selection = getSelectedFolderLocked(
                        context.getApplicationContext());
                if (selection == null) {
                    return "No folder selected";
                }
                if (selection.mode == SelectionMode.DIRECT_PRIMARY) {
                    if (selection.relativePath.isEmpty()) {
                        return "Internal storage";
                    }
                    if (Environment.DIRECTORY_DOWNLOADS.equals(selection.relativePath)) {
                        return "Download";
                    }
                    int slash = selection.relativePath.lastIndexOf('/');
                    return slash < 0
                            ? selection.relativePath
                            : selection.relativePath.substring(slash + 1);
                }
                String documentId = DocumentsContract.getTreeDocumentId(selection.treeUri);
                int separator = documentId.indexOf(':');
                String relative = separator < 0 ? "" : documentId.substring(separator + 1);
                if (relative.isEmpty()) {
                    return "Internal storage";
                }
                int slash = relative.lastIndexOf('/');
                return slash < 0 ? relative : relative.substring(slash + 1);
            } catch (IllegalArgumentException | SelectionException exception) {
                return "Saved folder unavailable";
            }
        }
    }

    /** Releases the saved grant, when present, and forgets either selection type. */
    public static boolean clearSelectedTree(Context context) {
        Context appContext = context.getApplicationContext();
        synchronized (SELECTION_LOCK) {
            boolean cleared = preferences(appContext).edit()
                    .remove(KEY_SELECTION_MODE)
                    .remove(KEY_TREE_URI)
                    .remove(KEY_PRIMARY_RELATIVE_PATH)
                    .commit();
            if (cleared) {
                releaseUnusedPersistedPermissionsLocked(appContext);
            }
            return cleared;
        }
    }

    /**
     * Pins the currently selected folder for one SSH connection.
     *
     * <p>Changing or removing the selection does not release this connection's Android tree
     * grant. The old grant is released after the final connection using it closes.</p>
     */
    public static FolderLease acquireSelectedFolder(Context context) throws SelectionException {
        Context appContext = context.getApplicationContext();
        synchronized (SELECTION_LOCK) {
            StoredSelection selection = getSelectedFolderLocked(appContext);
            if (selection == null) {
                throw new SelectionException(
                        "Choose a shared folder before opening a new SSH session.");
            }
            AccessResult access = checkSelectedFolderAccess(appContext, selection, false);
            if (!access.isReady() || access.getRootDirectory() == null) {
                throw new SelectionException(access.getMessage());
            }
            Uri treeUri = selection.mode == SelectionMode.TREE ? selection.treeUri : null;
            if (treeUri != null) {
                ACTIVE_TREE_LEASES.put(
                        treeUri, ACTIVE_TREE_LEASES.getOrDefault(treeUri, 0) + 1);
            }
            return new FolderLease(appContext, treeUri, access.getRootDirectory());
        }
    }

    /** Releases stale grants left after process restart or a completed folder change. */
    public static void releaseUnusedPersistedPermissions(Context context) {
        synchronized (SELECTION_LOCK) {
            releaseUnusedPersistedPermissionsLocked(context.getApplicationContext());
        }
    }

    /** Checks the saved folder and performs an actual create/write/fsync/delete probe. */
    public static AccessResult checkRawPathAccess(Context context) {
        Context appContext = context.getApplicationContext();
        synchronized (SELECTION_LOCK) {
            try {
                StoredSelection selection = getSelectedFolderLocked(appContext);
                if (selection == null) {
                    return noSelection();
                }
                return checkSelectedFolderAccess(appContext, selection, true);
            } catch (SelectionException exception) {
                return invalidSelection(exception.getMessage());
            }
        }
    }

    /** Performs the same permission/path checks without creating a visible probe file. */
    public static AccessResult inspectRawPathAccess(Context context) {
        Context appContext = context.getApplicationContext();
        synchronized (SELECTION_LOCK) {
            try {
                StoredSelection selection = getSelectedFolderLocked(appContext);
                if (selection == null) {
                    return noSelection();
                }
                return checkSelectedFolderAccess(appContext, selection, false);
            } catch (SelectionException exception) {
                return invalidSelection(exception.getMessage());
            }
        }
    }

    /** Returns whether Android 11+ still needs its special All files access grant. */
    public static boolean needsAllFilesAccess() {
        boolean isExternalStorageManager = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && Environment.isExternalStorageManager();
        return StorageAccessPolicy.requiresAllFilesAccess(
                Build.VERSION.SDK_INT, isExternalStorageManager);
    }

    /**
     * Checks whether a selected tree can safely be used through raw file APIs.
     *
     * <p>Android 8 through 10 use legacy runtime storage permissions. Android 11
     * and newer require All files access so the native runtime can use the
     * canonical path selected through SAF.</p>
     */
    public static AccessResult checkRawPathAccess(Context context, Uri treeUri) {
        return checkRawPathAccess(context, treeUri, true);
    }

    private static AccessResult checkRawPathAccess(
            Context context, Uri treeUri, boolean performWriteProbe) {
        final File rootDirectory;
        try {
            rootDirectory = resolvePrimaryTreePath(treeUri);
        } catch (SelectionException exception) {
            return AccessResult.failure(
                    AccessStatus.INVALID_SELECTION,
                    exception.getMessage(),
                    treeUri,
                    null);
        }
        return checkResolvedPathAccess(
                context.getApplicationContext(), treeUri, rootDirectory, true, performWriteProbe);
    }

    private static AccessResult checkSelectedFolderAccess(
            Context context, StoredSelection selection, boolean performWriteProbe) {
        if (selection.mode == SelectionMode.TREE) {
            return checkRawPathAccess(context, selection.treeUri, performWriteProbe);
        }
        final File rootDirectory;
        try {
            rootDirectory = resolvePrimaryRelativePath(selection.relativePath);
        } catch (SelectionException exception) {
            return invalidSelection(exception.getMessage());
        }
        return checkResolvedPathAccess(
                context.getApplicationContext(), null, rootDirectory, false, performWriteProbe);
    }

    private static AccessResult checkResolvedPathAccess(
            Context context,
            Uri treeUri,
            File rootDirectory,
            boolean requirePersistedTreeGrant,
            boolean performWriteProbe) {
        Context appContext = context.getApplicationContext();
        if (needsAllFilesAccess()) {
            return AccessResult.failure(
                    AccessStatus.ALL_FILES_ACCESS_MISSING,
                    "Allow all files access so native SSH commands and SFTP can use the "
                            + "selected folder.",
                    treeUri,
                    null);
        }

        if (requirePersistedTreeGrant
                && !hasPersistedReadWritePermission(appContext, treeUri)) {
            return AccessResult.failure(
                    AccessStatus.PERSISTED_GRANT_MISSING,
                    "Android no longer grants read and write access to this folder.",
                    treeUri,
                    null);
        }

        if (StorageAccessPolicy.requiresLegacyRuntimePermission(Build.VERSION.SDK_INT)
                && (appContext.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED
                        || appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED)) {
            return AccessResult.failure(
                    AccessStatus.RUNTIME_PERMISSION_MISSING,
                    "Allow both Files and media permissions before starting the server.",
                    treeUri,
                    null);
        }

        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
                && !Environment.isExternalStorageLegacy(rootDirectory)) {
            return AccessResult.failure(
                    AccessStatus.LEGACY_STORAGE_DISABLED,
                    "Android legacy external-storage access is not active for PocketSSH.",
                    treeUri,
                    rootDirectory);
        }

        String storageState = Environment.getExternalStorageState(rootDirectory);
        if (!Environment.MEDIA_MOUNTED.equals(storageState)) {
            return AccessResult.failure(
                    AccessStatus.STORAGE_NOT_MOUNTED,
                    "The selected storage is not mounted for read and write access.",
                    treeUri,
                    rootDirectory);
        }

        if (!rootDirectory.isDirectory()) {
            return AccessResult.failure(
                    AccessStatus.NOT_A_DIRECTORY,
                    "The selected folder no longer exists or is not a directory.",
                    treeUri,
                    rootDirectory);
        }
        if (!rootDirectory.canRead()) {
            return AccessResult.failure(
                    AccessStatus.NOT_READABLE,
                    "PocketSSH cannot read the selected folder.",
                    treeUri,
                    rootDirectory);
        }
        if (!rootDirectory.canWrite()) {
            return AccessResult.failure(
                    AccessStatus.NOT_WRITABLE,
                    "PocketSSH cannot write to the selected folder.",
                    treeUri,
                    rootDirectory);
        }

        if (performWriteProbe) {
            String probeError = probeWriteAccess(rootDirectory);
            if (probeError != null) {
                return AccessResult.failure(
                        AccessStatus.WRITE_PROBE_FAILED,
                        probeError,
                        treeUri,
                        rootDirectory);
            }
        }

        return AccessResult.ready(treeUri, rootDirectory);
    }

    private static AccessResult noSelection() {
        return AccessResult.failure(
                AccessStatus.NO_SELECTION,
                "Choose a shared folder before starting the SSH server.",
                null,
                null);
    }

    private static AccessResult invalidSelection(String message) {
        return AccessResult.failure(
                AccessStatus.INVALID_SELECTION,
                message == null ? "The saved folder selection is invalid." : message,
                null,
                null);
    }

    /**
     * Converts an External Storage Documents primary tree URI into a canonical path.
     * This method validates URI structure and path containment only; it does not claim
     * that raw access is available on the current Android version.
     */
    public static File resolvePrimaryTreePath(Uri treeUri) throws SelectionException {
        if (treeUri == null
                || !"content".equals(treeUri.getScheme())
                || !EXTERNAL_STORAGE_AUTHORITY.equals(treeUri.getAuthority())
                || !DocumentsContract.isTreeUri(treeUri)) {
            throw new SelectionException(
                    "Choose a folder from this device's primary shared storage.");
        }

        final String treeDocumentId;
        try {
            treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (IllegalArgumentException exception) {
            throw new SelectionException("The selected folder URI is malformed.", exception);
        }

        int separatorIndex = treeDocumentId.indexOf(':');
        if (separatorIndex < 0) {
            throw new SelectionException("The selected folder does not identify a storage volume.");
        }

        String volumeId = treeDocumentId.substring(0, separatorIndex);
        String relativePath = treeDocumentId.substring(separatorIndex + 1);
        if (!PRIMARY_VOLUME_ID.equals(volumeId)) {
            throw new SelectionException(
                    "Only folders on this device's primary shared storage are supported.");
        }
        return resolvePrimaryRelativePath(relativePath);
    }

    /** Resolves one strict relative path below the real primary shared-storage root. */
    static File resolvePrimaryRelativePath(String relativePath) throws SelectionException {
        try {
            return PrimaryStoragePathPolicy.resolve(
                    Environment.getExternalStorageDirectory(), relativePath);
        } catch (PrimaryStoragePathPolicy.InvalidPathException exception) {
            throw new SelectionException(exception.getMessage(), exception);
        }
    }

    /** Returns true only when Android's retained grant contains both access modes. */
    public static boolean hasPersistedReadWritePermission(Context context, Uri treeUri) {
        if (treeUri == null) {
            return false;
        }
        List<android.content.UriPermission> permissions =
                context.getApplicationContext()
                        .getContentResolver()
                        .getPersistedUriPermissions();
        for (android.content.UriPermission permission : permissions) {
            if (treeUri.equals(permission.getUri())
                    && permission.isReadPermission()
                    && permission.isWritePermission()) {
                return true;
            }
        }
        return false;
    }

    private static String probeWriteAccess(File rootDirectory) {
        File probeFile = null;
        String failure = null;
        try {
            probeFile = File.createTempFile(".pocketssh-write-probe-", ".tmp", rootDirectory);
            byte[] probeBytes = "PocketSSH storage probe\n"
                    .getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream output = new FileOutputStream(probeFile, false)) {
                output.write(probeBytes);
                output.flush();
                output.getFD().sync();
            }
            if (probeFile.length() != probeBytes.length) {
                failure = "The selected folder did not preserve the storage write probe.";
            }
        } catch (IOException | SecurityException exception) {
            failure = "PocketSSH could not create, write, and sync a file in the selected folder.";
        } finally {
            if (probeFile != null && probeFile.exists() && !probeFile.delete()) {
                failure = "PocketSSH wrote a probe file but Android would not delete it.";
            }
        }
        return failure;
    }

    private static StoredSelection getSelectedFolderLocked(Context context)
            throws SelectionException {
        SharedPreferences stored = preferences(context.getApplicationContext());
        final String mode;
        final String uriValue;
        try {
            mode = stored.getString(KEY_SELECTION_MODE, null);
            uriValue = stored.getString(KEY_TREE_URI, null);
        } catch (ClassCastException exception) {
            throw new SelectionException("The saved folder selection is damaged.", exception);
        }

        // Backward compatibility: releases through v0.2.9 stored only a tree URI.
        if (mode == null) {
            if (uriValue == null || uriValue.isEmpty()) {
                if (stored.contains(KEY_PRIMARY_RELATIVE_PATH)) {
                    throw new SelectionException("The saved folder selection is damaged.");
                }
                return null;
            }
            return StoredSelection.tree(Uri.parse(uriValue));
        }
        if (MODE_TREE.equals(mode)) {
            if (uriValue == null || uriValue.isEmpty()) {
                throw new SelectionException("The saved folder selection is missing its URI.");
            }
            return StoredSelection.tree(Uri.parse(uriValue));
        }
        if (MODE_DIRECT_PRIMARY.equals(mode)) {
            if (!stored.contains(KEY_PRIMARY_RELATIVE_PATH)) {
                throw new SelectionException("The saved direct folder path is missing.");
            }
            final String relativePath;
            try {
                relativePath = stored.getString(KEY_PRIMARY_RELATIVE_PATH, null);
            } catch (ClassCastException exception) {
                throw new SelectionException("The saved direct folder path is damaged.", exception);
            }
            if (relativePath == null) {
                throw new SelectionException("The saved direct folder path is missing.");
            }
            try {
                PrimaryStoragePathPolicy.validateRelativePath(relativePath);
            } catch (PrimaryStoragePathPolicy.InvalidPathException exception) {
                throw new SelectionException(exception.getMessage(), exception);
            }
            return StoredSelection.direct(relativePath);
        }
        throw new SelectionException("The saved folder selection type is not supported.");
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static void releaseFolderLease(Context context, Uri treeUri) {
        if (treeUri == null) {
            return;
        }
        synchronized (SELECTION_LOCK) {
            Integer current = ACTIVE_TREE_LEASES.get(treeUri);
            if (current == null || current <= 1) {
                ACTIVE_TREE_LEASES.remove(treeUri);
            } else {
                ACTIVE_TREE_LEASES.put(treeUri, current - 1);
            }
            releaseUnusedPersistedPermissionsLocked(context.getApplicationContext());
        }
    }

    private static void releaseUnusedPersistedPermissionsLocked(Context context) {
        Uri selectedTreeUri = getSelectedTreeUriLocked(context);
        List<android.content.UriPermission> permissions =
                context.getContentResolver().getPersistedUriPermissions();
        for (android.content.UriPermission permission : permissions) {
            Uri treeUri = permission.getUri();
            if (!isManagedTreeUri(treeUri)
                    || treeUri.equals(selectedTreeUri)
                    || ACTIVE_TREE_LEASES.containsKey(treeUri)) {
                continue;
            }
            releasePersistedPermissionQuietly(context, treeUri);
        }
    }

    private enum SelectionMode {
        TREE,
        DIRECT_PRIMARY
    }

    private static final class StoredSelection {
        private final SelectionMode mode;
        private final Uri treeUri;
        private final String relativePath;

        private StoredSelection(SelectionMode mode, Uri treeUri, String relativePath) {
            this.mode = mode;
            this.treeUri = treeUri;
            this.relativePath = relativePath;
        }

        private static StoredSelection tree(Uri treeUri) {
            return new StoredSelection(SelectionMode.TREE, treeUri, null);
        }

        private static StoredSelection direct(String relativePath) {
            return new StoredSelection(SelectionMode.DIRECT_PRIMARY, null, relativePath);
        }
    }

    private static boolean isManagedTreeUri(Uri treeUri) {
        return treeUri != null
                && "content".equals(treeUri.getScheme())
                && EXTERNAL_STORAGE_AUTHORITY.equals(treeUri.getAuthority())
                && DocumentsContract.isTreeUri(treeUri);
    }

    private static void releasePersistedPermissionQuietly(Context context, Uri treeUri) {
        int accessFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            context.getContentResolver().releasePersistableUriPermission(treeUri, accessFlags);
        } catch (SecurityException ignored) {
            // The permission may already have been revoked; the stored selection is still cleared.
        }
    }

    /** Immutable selected-folder snapshot held by one SSH connection. */
    public static final class FolderLease implements AutoCloseable {
        private final Context context;
        private final Uri treeUri;
        private final File rootDirectory;
        private final AtomicBoolean closed = new AtomicBoolean();

        private FolderLease(Context context, Uri treeUri, File rootDirectory) {
            this.context = context;
            this.treeUri = treeUri;
            this.rootDirectory = rootDirectory;
        }

        public Uri getTreeUri() {
            return treeUri;
        }

        public File getRootDirectory() {
            return rootDirectory;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                releaseFolderLease(context, treeUri);
            }
        }
    }

    public enum AccessStatus {
        READY,
        NO_SELECTION,
        ALL_FILES_ACCESS_MISSING,
        PERSISTED_GRANT_MISSING,
        RUNTIME_PERMISSION_MISSING,
        INVALID_SELECTION,
        LEGACY_STORAGE_DISABLED,
        STORAGE_NOT_MOUNTED,
        NOT_A_DIRECTORY,
        NOT_READABLE,
        NOT_WRITABLE,
        WRITE_PROBE_FAILED
    }

    public static final class AccessResult {
        private final AccessStatus status;
        private final String message;
        private final Uri treeUri;
        private final File rootDirectory;

        private AccessResult(
                AccessStatus status,
                String message,
                Uri treeUri,
                File rootDirectory) {
            this.status = status;
            this.message = message;
            this.treeUri = treeUri;
            this.rootDirectory = rootDirectory;
        }

        private static AccessResult ready(Uri treeUri, File rootDirectory) {
            return new AccessResult(
                    AccessStatus.READY,
                    "The selected folder is ready for SSH and SFTP access.",
                    treeUri,
                    rootDirectory);
        }

        private static AccessResult failure(
                AccessStatus status,
                String message,
                Uri treeUri,
                File rootDirectory) {
            return new AccessResult(status, message, treeUri, rootDirectory);
        }

        public boolean isReady() {
            return status == AccessStatus.READY;
        }

        public AccessStatus getStatus() {
            return status;
        }

        public String getMessage() {
            return message;
        }

        public Uri getTreeUri() {
            return treeUri;
        }

        /** Returns a canonical directory only after structural path resolution. */
        public File getRootDirectory() {
            return rootDirectory;
        }
    }

    public static final class SelectionException extends Exception {
        public SelectionException(String message) {
            super(message);
        }

        public SelectionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
