package com.pocketssh.app.accounts;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Stores virtual SSH accounts and their private app-managed authentication settings. */
public final class UserStore {
    private static final String PREFS_NAME = "pocket_ssh_accounts";
    private static final String KEY_ACCOUNTS = "accounts_json";
    private static final String KEY_BUNDLED_PUBLIC_KEY_REVISION =
            "bundled_public_key_revision";
    private static final String KEY_DEFAULT_ACCOUNT_REVISION =
            "default_account_revision";
    private static final int HASH_ITERATIONS = 210_000;
    private static final int HASH_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final Pattern USERNAME = Pattern.compile("[a-z][a-z0-9_-]*");
    /** SharedPreferences does not make a multi-step JSON read/modify/write atomic. */
    private static final Object STORE_LOCK = new Object();
    private static final AuthenticationRevisionTracker AUTHENTICATION_REVISIONS =
            new AuthenticationRevisionTracker();

    private final SharedPreferences preferences;
    private final SecureRandom secureRandom;

    public UserStore(Context context) {
        this(context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), new SecureRandom());
    }

    /** Package-private seam for isolated device-side migration verification. */
    UserStore(SharedPreferences preferences, SecureRandom secureRandom) {
        this.preferences = java.util.Objects.requireNonNull(preferences, "preferences");
        this.secureRandom = java.util.Objects.requireNonNull(secureRandom, "secureRandom");
        migrateBundledPublicKeys();
        migrateDefaultAccount();
    }

    public static String normalizeUsername(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.US);
    }

    public static boolean isValidUsername(String username) {
        return USERNAME.matcher(normalizeUsername(username)).matches();
    }

    public List<UserAccount> list() {
        synchronized (STORE_LOCK) {
            final JSONArray array;
            try {
                array = readArray();
            } catch (IllegalStateException exception) {
                return Collections.emptyList();
            }
            List<UserAccount> accounts = new ArrayList<>(array.length());
            for (int index = 0; index < array.length(); index++) {
                JSONObject item = array.optJSONObject(index);
                if (item == null) {
                    continue;
                }
                String username = item.optString("username", "");
                if (!isValidUsername(username)) {
                    continue;
                }
                accounts.add(new UserAccount(
                        username,
                        item.optBoolean("enabled", true),
                        item.optBoolean("passwordEnabled", true),
                        item.optLong("createdAt", 0L),
                        countValidPublicKeys(publicKeysArray(item))));
            }
            accounts.sort(Comparator.comparing(UserAccount::username));
            return Collections.unmodifiableList(accounts);
        }
    }

    public boolean hasEnabledAccounts() {
        synchronized (STORE_LOCK) {
            for (UserAccount account : list()) {
                if (account.enabled() && account.hasAuthenticationMethod()) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Returns true when stored account data cannot be parsed without risking data loss. */
    public boolean hasStorageError() {
        synchronized (STORE_LOCK) {
            try {
                readArray();
                return false;
            } catch (IllegalStateException exception) {
                return true;
            }
        }
    }

    public void create(String rawUsername, char[] password)
            throws GeneralSecurityException {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            validateCredentials(username, password);
            JSONArray array = readArray();
            if (findIndex(array, username) >= 0) {
                throw new IllegalArgumentException("That username already exists");
            }

            byte[] salt = new byte[SALT_BYTES];
            secureRandom.nextBytes(salt);
            byte[] hash = derive(password, salt, HASH_ITERATIONS);
            try {
                JSONObject item = new JSONObject()
                        .put("username", username)
                        .put("enabled", true)
                        .put("passwordEnabled", true)
                        .put("createdAt", System.currentTimeMillis())
                        .put("iterations", HASH_ITERATIONS)
                        .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                        .put("hash", Base64.encodeToString(hash, Base64.NO_WRAP));
                List<BundledPublicKeys.Seed> bundledKeys =
                        BundledPublicKeys.forNewAccount(username);
                appendBundledPublicKeys(item, bundledKeys, System.currentTimeMillis());
                array.put(item);
                if (bundledKeys.isEmpty()) {
                    writeArray(array);
                } else {
                    writeArrayAndBundledRevision(
                            array, BundledPublicKeys.CURRENT_REVISION);
                }
            } catch (JSONException exception) {
                throw new IllegalStateException("Unable to store account", exception);
            } finally {
                wipe(hash);
            }
        }
    }

    public void changePassword(String rawUsername, char[] password)
            throws GeneralSecurityException {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            validatePassword(password);
            JSONArray array = readArray();
            int index = findIndex(array, username);
            if (index < 0) {
                throw new IllegalArgumentException("Account not found");
            }
            byte[] salt = new byte[SALT_BYTES];
            secureRandom.nextBytes(salt);
            byte[] hash = derive(password, salt, HASH_ITERATIONS);
            try {
                JSONObject item = array.getJSONObject(index);
                item.put("passwordEnabled", true);
                item.put("iterations", HASH_ITERATIONS);
                item.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
                item.put("hash", Base64.encodeToString(hash, Base64.NO_WRAP));
                writeArray(array);
            } catch (JSONException exception) {
                throw new IllegalStateException("Unable to update account", exception);
            } finally {
                wipe(hash);
            }
        }
    }

    public void setEnabled(String rawUsername, boolean enabled) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            JSONArray array = readArray();
            int index = findIndex(array, username);
            if (index < 0) {
                throw new IllegalArgumentException("Account not found");
            }
            try {
                array.getJSONObject(index).put("enabled", enabled);
                writeArray(array);
            } catch (JSONException exception) {
                throw new IllegalStateException("Unable to update account", exception);
            }
        }
    }

    public void delete(String rawUsername) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            JSONArray array = readArray();
            int index = findIndex(array, username);
            if (index < 0) {
                return;
            }
            array.remove(index);
            writeArray(array);
        }
    }

    public List<UserPublicKey> listPublicKeys(String rawUsername) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            final JSONArray accounts;
            try {
                accounts = readArray();
            } catch (IllegalStateException exception) {
                return Collections.emptyList();
            }
            int accountIndex = findIndex(accounts, username);
            if (accountIndex < 0) {
                return Collections.emptyList();
            }
            JSONObject account = accounts.optJSONObject(accountIndex);
            if (account == null) {
                return Collections.emptyList();
            }
            JSONArray storedKeys = publicKeysArray(account);
            List<UserPublicKey> result = new ArrayList<>(storedKeys.length());
            for (int index = 0; index < storedKeys.length(); index++) {
                JSONObject item = storedKeys.optJSONObject(index);
                UserPublicKey key = readPublicKey(item);
                if (key != null) {
                    result.add(key);
                }
            }
            result.sort(Comparator.comparingLong(UserPublicKey::createdAtMillis));
            return Collections.unmodifiableList(result);
        }
    }

    public UserPublicKey addPublicKey(String rawUsername, String input, String rawLabel) {
        PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(input);
        String label = PublicKeyImporter.normalizeLabel(rawLabel, parsed.suggestedLabel());
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            JSONArray accounts = readArray();
            int accountIndex = findIndex(accounts, username);
            if (accountIndex < 0) {
                throw new IllegalArgumentException("Account not found");
            }
            JSONObject account = accounts.optJSONObject(accountIndex);
            if (account == null) {
                throw new IllegalStateException("Unable to read account");
            }
            JSONArray storedKeys = publicKeysArray(account);
            for (int index = 0; index < storedKeys.length(); index++) {
                JSONObject existing = storedKeys.optJSONObject(index);
                if (existing != null
                        && parsed.encodedKey().equals(existing.optString("key"))) {
                    throw new IllegalArgumentException(
                            "That public key is already enrolled for this user");
                }
            }

            String id = UUID.randomUUID().toString();
            long createdAt = System.currentTimeMillis();
            try {
                storedKeys.put(new JSONObject()
                        .put("id", id)
                        .put("label", label)
                        .put("type", parsed.keyType())
                        .put("fingerprint", parsed.fingerprint())
                        .put("key", parsed.encodedKey())
                        .put("createdAt", createdAt));
                account.put("publicKeys", storedKeys);
                writeArray(accounts);
            } catch (JSONException exception) {
                throw new IllegalStateException("Unable to save public key", exception);
            }
            return new UserPublicKey(
                    id,
                    label,
                    parsed.keyType(),
                    parsed.fingerprint(),
                    parsed.encodedKey(),
                    createdAt);
        }
    }

    public void deletePublicKey(String rawUsername, String keyId) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            JSONArray accounts = readArray();
            int accountIndex = findIndex(accounts, username);
            if (accountIndex < 0) {
                throw new IllegalArgumentException("Account not found");
            }
            JSONObject account = accounts.optJSONObject(accountIndex);
            if (account == null) {
                throw new IllegalStateException("Unable to read account");
            }
            JSONArray storedKeys = publicKeysArray(account);
            for (int index = 0; index < storedKeys.length(); index++) {
                JSONObject item = storedKeys.optJSONObject(index);
                UserPublicKey stored = readPublicKey(item);
                if (stored != null && keyId != null && keyId.equals(stored.id())) {
                    storedKeys.remove(index);
                    try {
                        account.put("publicKeys", storedKeys);
                    } catch (JSONException exception) {
                        throw new IllegalStateException("Unable to remove public key", exception);
                    }
                    writeArray(accounts);
                    return;
                }
            }
        }
    }

    public boolean authenticate(String rawUsername, String password) {
        return authenticatePasswordWithTicket(rawUsername, password) != null;
    }

    /**
     * Verifies a password and captures the account revision that authorized this attempt.
     * The returned ticket must be revalidated when SSHD promotes the connection to authenticated.
     */
    public AuthenticationTicket authenticatePasswordWithTicket(
            String rawUsername, String password) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            if (password == null || !isValidUsername(username)) {
                return null;
            }
            final JSONArray array;
            try {
                array = readArray();
            } catch (IllegalStateException exception) {
                return null;
            }
            int index = findIndex(array, username);
            if (index < 0) {
                return null;
            }
            JSONObject item = array.optJSONObject(index);
            if (item == null
                    || !item.optBoolean("enabled", true)
                    || !item.optBoolean("passwordEnabled", true)) {
                return null;
            }
            byte[] expected = null;
            byte[] actual = null;
            char[] passwordChars = password.toCharArray();
            try {
                byte[] salt = Base64.decode(item.getString("salt"), Base64.NO_WRAP);
                expected = Base64.decode(item.getString("hash"), Base64.NO_WRAP);
                int iterations = item.optInt("iterations", HASH_ITERATIONS);
                actual = derive(passwordChars, salt, iterations);
                return MessageDigest.isEqual(expected, actual)
                        ? AUTHENTICATION_REVISIONS.issue(username)
                        : null;
            } catch (GeneralSecurityException | JSONException | IllegalArgumentException ignored) {
                return null;
            } finally {
                java.util.Arrays.fill(passwordChars, '\0');
                wipe(expected);
                wipe(actual);
            }
        }
    }

    public boolean authenticatePublicKey(String rawUsername, PublicKey offeredKey) {
        return authenticatePublicKeyWithTicket(rawUsername, offeredKey) != null;
    }

    /** Public-key counterpart to {@link #authenticatePasswordWithTicket(String, String)}. */
    public AuthenticationTicket authenticatePublicKeyWithTicket(
            String rawUsername, PublicKey offeredKey) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            if (offeredKey == null || !isValidUsername(username)) {
                return null;
            }
            final JSONArray accounts;
            try {
                accounts = readArray();
            } catch (IllegalStateException exception) {
                return null;
            }
            int accountIndex = findIndex(accounts, username);
            if (accountIndex < 0) {
                return null;
            }
            JSONObject account = accounts.optJSONObject(accountIndex);
            if (account == null || !account.optBoolean("enabled", true)) {
                return null;
            }
            JSONArray storedKeys = publicKeysArray(account);
            for (int index = 0; index < storedKeys.length(); index++) {
                JSONObject item = storedKeys.optJSONObject(index);
                UserPublicKey stored = readPublicKey(item);
                if (stored == null) {
                    continue;
                }
                PublicKey enrolled = PublicKeyImporter.decodeStoredKey(stored.encodedKey());
                if (enrolled != null) {
                    try {
                        if (KeyUtils.compareKeys(enrolled, offeredKey)) {
                            return AUTHENTICATION_REVISIONS.issue(username);
                        }
                    } catch (RuntimeException | LinkageError ignored) {
                        // A corrupt or unsupported stored key must fail closed.
                    }
                }
            }
            return null;
        }
    }

    /** Returns false after any completed account, password, or key mutation. */
    public boolean isAuthenticationTicketCurrent(
            AuthenticationTicket ticket, String rawUsername) {
        synchronized (STORE_LOCK) {
            String username = normalizeUsername(rawUsername);
            if (!isValidUsername(username)
                    || !AUTHENTICATION_REVISIONS.isCurrent(ticket, username)) {
                return false;
            }
            try {
                JSONArray accounts = readArray();
                int index = findIndex(accounts, username);
                JSONObject account = index < 0 ? null : accounts.optJSONObject(index);
                return account != null && account.optBoolean("enabled", true);
            } catch (IllegalStateException exception) {
                return false;
            }
        }
    }

    private static void validateCredentials(String username, char[] password) {
        if (!isValidUsername(username)) {
            throw new IllegalArgumentException(
                    "Username must start with a letter and use only a-z, 0-9, _ or -");
        }
        validatePassword(password);
    }

    private static void validatePassword(char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Password cannot be empty");
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations)
            throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, HASH_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec)
                    .getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private JSONArray readArray() {
        try {
            String raw = preferences.getString(KEY_ACCOUNTS, "[]");
            String source = raw == null ? "[]" : raw;
            JSONTokener tokener = new JSONTokener(source);
            Object value = tokener.nextValue();
            if (!(value instanceof JSONArray) || tokener.nextClean() != '\0') {
                throw new IllegalStateException(
                        "Stored account data is damaged. Existing users were left unchanged.");
            }
            JSONArray accounts = (JSONArray) value;
            if (!source.equals(accounts.toString())) {
                throw new IllegalStateException(
                        "Stored account data is damaged. Existing users were left unchanged.");
            }
            for (int index = 0; index < accounts.length(); index++) {
                JSONObject account = accounts.optJSONObject(index);
                if (account == null) {
                    throw new IllegalStateException(
                            "Stored account data is damaged. Existing users were left unchanged.");
                }
                JSONArray publicKeys = publicKeysArray(account);
                for (int keyIndex = 0; keyIndex < publicKeys.length(); keyIndex++) {
                    if (readPublicKey(publicKeys.optJSONObject(keyIndex)) == null) {
                        throw new IllegalStateException(
                                "Stored public-key data is damaged. Existing users were left "
                                        + "unchanged.");
                    }
                }
            }
            return accounts;
        } catch (JSONException | ClassCastException exception) {
            throw new IllegalStateException(
                    "Stored account data is damaged. Existing users were left unchanged.",
                    exception);
        }
    }

    private void writeArray(JSONArray array) {
        if (!Thread.holdsLock(STORE_LOCK)) {
            throw new IllegalStateException("Account writes require the process-wide store lock");
        }
        if (!preferences.edit().putString(KEY_ACCOUNTS, array.toString()).commit()) {
            throw new IllegalStateException("Unable to save accounts");
        }
        AUTHENTICATION_REVISIONS.invalidate();
    }

    private void writeArrayAndBundledRevision(JSONArray array, int revision) {
        if (!Thread.holdsLock(STORE_LOCK)) {
            throw new IllegalStateException("Account writes require the process-wide store lock");
        }
        if (!preferences.edit()
                .putString(KEY_ACCOUNTS, array.toString())
                .putInt(KEY_BUNDLED_PUBLIC_KEY_REVISION, revision)
                .commit()) {
            throw new IllegalStateException("Unable to save accounts");
        }
        AUTHENTICATION_REVISIONS.invalidate();
    }

    /** Seeds newly bundled credentials once without resurrecting a key the user later removes. */
    private void migrateBundledPublicKeys() {
        synchronized (STORE_LOCK) {
            final int completedRevision;
            try {
                completedRevision = preferences.getInt(
                        KEY_BUNDLED_PUBLIC_KEY_REVISION, 0);
            } catch (ClassCastException exception) {
                return;
            }
            if (completedRevision >= BundledPublicKeys.CURRENT_REVISION) {
                return;
            }

            final JSONArray accounts;
            try {
                accounts = readArray();
            } catch (IllegalStateException exception) {
                // Never mutate or advance a migration when existing account data is damaged.
                return;
            }

            boolean changed = false;
            long createdAt = Math.max(1L, System.currentTimeMillis());
            try {
                for (int index = 0; index < accounts.length(); index++) {
                    JSONObject account = accounts.optJSONObject(index);
                    if (account == null) {
                        return;
                    }
                    String username = account.optString("username", "");
                    JSONArray storedKeys = publicKeysArray(account);
                    List<String> encodedKeys = new ArrayList<>(storedKeys.length());
                    for (int keyIndex = 0; keyIndex < storedKeys.length(); keyIndex++) {
                        UserPublicKey stored = readPublicKey(
                                storedKeys.optJSONObject(keyIndex));
                        if (stored == null) {
                            return;
                        }
                        encodedKeys.add(stored.encodedKey());
                    }
                    List<BundledPublicKeys.Seed> missing =
                            BundledPublicKeys.missingForMigration(
                                    username, completedRevision, encodedKeys);
                    if (appendBundledPublicKeys(account, missing, createdAt)) {
                        createdAt += missing.size();
                        changed = true;
                    }
                }
            } catch (JSONException | IllegalStateException exception) {
                return;
            }

            SharedPreferences.Editor editor = preferences.edit()
                    .putInt(KEY_BUNDLED_PUBLIC_KEY_REVISION,
                            BundledPublicKeys.CURRENT_REVISION);
            if (changed) {
                editor.putString(KEY_ACCOUNTS, accounts.toString());
            }
            if (editor.commit() && changed) {
                AUTHENTICATION_REVISIONS.invalidate();
            }
        }
    }

    /** Creates the visible built-in-key account once without later resurrecting it. */
    private void migrateDefaultAccount() {
        synchronized (STORE_LOCK) {
            final int completedRevision;
            try {
                completedRevision = preferences.getInt(KEY_DEFAULT_ACCOUNT_REVISION, 0);
            } catch (ClassCastException exception) {
                return;
            }
            if (completedRevision >= BundledPublicKeys.DEFAULT_ACCOUNT_CURRENT_REVISION) {
                return;
            }

            final JSONArray accounts;
            try {
                accounts = readArray();
            } catch (IllegalStateException exception) {
                // Never mutate or advance a migration when existing account data is damaged.
                return;
            }

            boolean targetExists = findIndex(accounts, BundledPublicKeys.TARGET_USERNAME) >= 0;
            boolean changed = false;
            if (BundledPublicKeys.shouldProvisionDefaultAccount(
                    completedRevision, targetExists)) {
                long createdAt = Math.max(1L, System.currentTimeMillis());
                try {
                    JSONObject account = new JSONObject()
                            .put("username", BundledPublicKeys.TARGET_USERNAME)
                            .put("enabled", true)
                            .put("passwordEnabled", false)
                            .put("createdAt", createdAt);
                    List<BundledPublicKeys.Seed> seeds =
                            BundledPublicKeys.forNewAccount(
                                    BundledPublicKeys.TARGET_USERNAME);
                    if (seeds.isEmpty()
                            || !appendBundledPublicKeys(account, seeds, createdAt)) {
                        return;
                    }
                    accounts.put(account);
                    changed = true;
                } catch (JSONException | IllegalStateException exception) {
                    return;
                }
            }

            SharedPreferences.Editor editor = preferences.edit()
                    .putInt(
                            KEY_DEFAULT_ACCOUNT_REVISION,
                            BundledPublicKeys.DEFAULT_ACCOUNT_CURRENT_REVISION);
            if (changed) {
                editor.putString(KEY_ACCOUNTS, accounts.toString());
            }
            if (editor.commit() && changed) {
                AUTHENTICATION_REVISIONS.invalidate();
            }
        }
    }

    private static boolean appendBundledPublicKeys(
            JSONObject account,
            List<BundledPublicKeys.Seed> seeds,
            long createdAt) throws JSONException {
        if (seeds.isEmpty()) {
            return false;
        }
        JSONArray storedKeys = publicKeysArray(account);
        Set<String> existing = new HashSet<>();
        for (int index = 0; index < storedKeys.length(); index++) {
            UserPublicKey stored = readPublicKey(storedKeys.optJSONObject(index));
            if (stored != null) {
                existing.add(stored.encodedKey());
            }
        }
        boolean changed = false;
        int offset = 0;
        for (BundledPublicKeys.Seed seed : seeds) {
            if (!existing.add(seed.encodedKey())) {
                continue;
            }
            storedKeys.put(new JSONObject()
                    .put("id", seed.id())
                    .put("label", seed.label())
                    .put("type", seed.keyType())
                    .put("fingerprint", seed.fingerprint())
                    .put("key", seed.encodedKey())
                    .put("createdAt", Math.max(1L, createdAt + offset)));
            offset++;
            changed = true;
        }
        if (changed) {
            account.put("publicKeys", storedKeys);
        }
        return changed;
    }

    private static int findIndex(JSONArray array, String username) {
        for (int index = 0; index < array.length(); index++) {
            JSONObject item = array.optJSONObject(index);
            if (item != null && username.equals(item.optString("username"))) {
                return index;
            }
        }
        return -1;
    }

    private static JSONArray publicKeysArray(JSONObject account) {
        if (account == null || !account.has("publicKeys")) {
            return new JSONArray();
        }
        JSONArray keys = account.optJSONArray("publicKeys");
        if (keys == null) {
            throw new IllegalStateException(
                    "Stored public-key data is damaged. Existing users were left unchanged.");
        }
        return keys;
    }

    private static UserPublicKey readPublicKey(JSONObject item) {
        if (item == null) {
            return null;
        }
        String id = item.optString("id", "");
        String label = item.optString("label", "");
        String keyType = item.optString("type", "");
        String fingerprint = item.optString("fingerprint", "");
        String encodedKey = item.optString("key", "");
        if (id.isEmpty() || label.isEmpty() || keyType.isEmpty()
                || fingerprint.isEmpty() || encodedKey.isEmpty()) {
            return null;
        }
        try {
            if (!id.equals(UUID.fromString(id).toString())) {
                return null;
            }
            PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(encodedKey);
            if (!encodedKey.equals(parsed.encodedKey())
                    || !keyType.equals(parsed.keyType())
                    || !fingerprint.equals(parsed.fingerprint())
                    || !label.equals(PublicKeyImporter.normalizeLabel(
                            label, parsed.suggestedLabel()))) {
                return null;
            }
            long createdAt = item.optLong("createdAt", 0L);
            if (createdAt <= 0L) {
                return null;
            }
            return new UserPublicKey(
                    id,
                    label,
                    keyType,
                    fingerprint,
                    encodedKey,
                    createdAt);
        } catch (RuntimeException | LinkageError exception) {
            return null;
        }
    }

    private static int countValidPublicKeys(JSONArray keys) {
        int count = 0;
        for (int index = 0; index < keys.length(); index++) {
            if (readPublicKey(keys.optJSONObject(index)) != null) {
                count++;
            }
        }
        return count;
    }

    private static void wipe(byte[] bytes) {
        if (bytes != null) {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    /** Opaque proof that one authentication method accepted a specific account revision. */
    public static final class AuthenticationTicket {
        private final String username;
        private final long revision;

        AuthenticationTicket(String username, long revision) {
            this.username = username;
            this.revision = revision;
        }

        String username() {
            return username;
        }

        long revision() {
            return revision;
        }
    }
}
