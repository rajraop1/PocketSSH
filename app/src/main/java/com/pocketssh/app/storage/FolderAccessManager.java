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
 * Owns the persisted Storage Access Framework tree selection used by PocketSSH.
 *
 * <p>Android 8 through 10 use legacy external-storage access. Android 11 and
 * newer require the user-controlled All files access special permission because
 * SAF tree grants do not provide native POSIX paths. The SAF grant is still
 * retained and checked to define the one folder exposed through SSH and SFTP.
 * Every operation remains confined to the canonical directory returned by
 * {@link AccessResult#getRootDirectory()}.</p>
 */
public final class FolderAccessManager {
    private static final String EXTERNAL_STORAGE_AUTHORITY =
            "com.android.externalstorage.documents";
    private static final String PRIMARY_VOLUME_ID = "primary";
    private static final String PREFERENCES_NAME = "pocketssh_folder_access";
    private static final String KEY_TREE_URI = "selected_tree_uri";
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

            Uri previousTreeUri = getSelectedTreeUriLocked(appContext);
            boolean saved = preferences(appContext).edit()
                    .putString(KEY_TREE_URI, treeUri.toString())
                    .commit();
            if (!saved) {
                releaseUnusedPersistedPermissionsLocked(appContext);
                throw new SelectionException("PocketSSH could not save the selected folder.");
            }

            releaseUnusedPersistedPermissionsLocked(appContext);
        }
        return treeUri;
    }

    /** Returns the last accepted tree URI, even if Android has since revoked its grant. */
    public static Uri getSelectedTreeUri(Context context) {
        synchronized (SELECTION_LOCK) {
            return getSelectedTreeUriLocked(context.getApplicationContext());
        }
    }

    private static Uri getSelectedTreeUriLocked(Context context) {
        String uriValue = preferences(context.getApplicationContext())
                .getString(KEY_TREE_URI, null);
        if (uriValue == null || uriValue.isEmpty()) {
            return null;
        }
        return Uri.parse(uriValue);
    }

    /** Releases the saved grant, when present, and forgets the folder selection. */
    public static boolean clearSelectedTree(Context context) {
        Context appContext = context.getApplicationContext();
        synchronized (SELECTION_LOCK) {
            boolean cleared = preferences(appContext).edit().remove(KEY_TREE_URI).commit();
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
            Uri treeUri = getSelectedTreeUriLocked(appContext);
            if (treeUri == null) {
                throw new SelectionException(
                        "Choose a shared folder before opening a new SSH session.");
            }
            AccessResult access = checkRawPathAccess(appContext, treeUri, false);
            if (!access.isReady() || access.getRootDirectory() == null) {
                throw new SelectionException(access.getMessage());
            }
            ACTIVE_TREE_LEASES.put(
                    treeUri, ACTIVE_TREE_LEASES.getOrDefault(treeUri, 0) + 1);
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
        Uri treeUri = getSelectedTreeUri(context);
        if (treeUri == null) {
            return AccessResult.failure(
                    AccessStatus.NO_SELECTION,
                    "Choose a shared folder before starting the SSH server.",
                    null,
                    null);
        }
        return checkRawPathAccess(context, treeUri, true);
    }

    /** Performs the same permission/path checks without creating a visible probe file. */
    public static AccessResult inspectRawPathAccess(Context context) {
        Uri treeUri = getSelectedTreeUri(context);
        if (treeUri == null) {
            return AccessResult.failure(
                    AccessStatus.NO_SELECTION,
                    "Choose a shared folder before starting the SSH server.",
                    null,
                    null);
        }
        return checkRawPathAccess(context, treeUri, false);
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
        Context appContext = context.getApplicationContext();
        if (needsAllFilesAccess()) {
            return AccessResult.failure(
                    AccessStatus.ALL_FILES_ACCESS_MISSING,
                    "Allow all files access so native SSH commands and SFTP can use the "
                            + "selected folder.",
                    treeUri,
                    null);
        }

        if (!hasPersistedReadWritePermission(appContext, treeUri)) {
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

        final File rootDirectory;
        try {
            rootDirectory = resolvePrimaryTreePath(treeUri);
        } catch (SelectionException exception) {
            return AccessResult.failure(
                    AccessStatus.INVALID_TREE,
                    exception.getMessage(),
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
        validateRelativePath(relativePath);

        try {
            File primaryRoot = Environment.getExternalStorageDirectory().getCanonicalFile();
            File candidate = relativePath.isEmpty()
                    ? primaryRoot
                    : new File(primaryRoot, relativePath).getCanonicalFile();
            String primaryPrefix = primaryRoot.getPath() + File.separator;
            if (!candidate.equals(primaryRoot)
                    && !candidate.getPath().startsWith(primaryPrefix)) {
                throw new SelectionException(
                        "The selected folder resolves outside primary shared storage.");
            }
            return candidate;
        } catch (IOException exception) {
            throw new SelectionException(
                    "PocketSSH could not resolve the selected folder path.", exception);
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

    private static void validateRelativePath(String relativePath) throws SelectionException {
        if (relativePath.indexOf('\0') >= 0
                || relativePath.startsWith("/")
                || relativePath.startsWith("\\")
                || new File(relativePath).isAbsolute()) {
            throw new SelectionException("The selected folder contains an invalid absolute path.");
        }

        String normalizedSeparators = relativePath.replace('\\', '/');
        String[] segments = normalizedSeparators.split("/", -1);
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw new SelectionException(
                        "The selected folder contains a parent-directory traversal.");
            }
        }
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

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static void releaseFolderLease(Context context, Uri treeUri) {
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
        INVALID_TREE,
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
