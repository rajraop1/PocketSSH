package com.pocketssh.app.accounts;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;

/** Isolated device-side checks for the one-time built-in-key account migration. */
public final class DefaultAccountMigrationInstrumentation {
    private static final String ACCOUNTS_KEY = "accounts_json";
    private static final String BUNDLED_KEY_REVISION = "bundled_public_key_revision";
    private static final String DEFAULT_ACCOUNT_REVISION = "default_account_revision";

    private DefaultAccountMigrationInstrumentation() {
    }

    public static void run(Context context) throws Exception {
        verifyFreshInstallAndDeletionPersistence(context);
        verifyVersion028Upgrade(context);
        verifyExistingDisabledAccount(context);
        verifyDeletedKeyOnExistingAccount(context);
        verifySettingPasswordEnablesPasswordLogin(context);
    }

    private static void verifyFreshInstallAndDeletionPersistence(Context context)
            throws Exception {
        SharedPreferences preferences = emptyPreferences(context, "fresh");
        try {
            UserStore users = newStore(preferences);
            UserAccount account = requireOnlyJumbojet(users);
            assertTrue(preferences.getInt(DEFAULT_ACCOUNT_REVISION, 0)
                            == BundledPublicKeys.DEFAULT_ACCOUNT_CURRENT_REVISION,
                    "default-account migration marker was not committed");
            assertTrue(account.enabled(), "fresh default account is disabled");
            assertTrue(!account.passwordEnabled(), "fresh default account has a password");
            assertTrue(account.publicKeyCount() == 1, "fresh default key is missing");
            assertTrue(users.hasEnabledAccounts(), "key-only account is not startup-ready");
            assertTrue(!users.authenticate("jumbojet", "guess"),
                    "key-only account accepted a password");

            List<UserPublicKey> keys = users.listPublicKeys("jumbojet");
            assertTrue(keys.size() == 1, "fresh default key list is wrong");
            assertTrue(
                    "SHA256:rR7Jd7USM4H3i99M61IMfxFDm51Z+7DvbE0ShGjwAbo"
                            .equals(keys.get(0).fingerprint()),
                    "fresh default key fingerprint is wrong");
            PublicKey offered = PublicKeyImporter.decodeStoredKey(keys.get(0).encodedKey());
            assertTrue(users.authenticatePublicKey("jumbojet", offered),
                    "fresh default key did not authenticate");

            users.deletePublicKey("jumbojet", keys.get(0).id());
            assertTrue(!users.hasEnabledAccounts(),
                    "account with no sign-in method remained startup-ready");
            UserStore afterKeyDeletion = newStore(preferences);
            assertTrue(afterKeyDeletion.listPublicKeys("jumbojet").isEmpty(),
                    "deleted default key was restored");

            afterKeyDeletion.delete("jumbojet");
            UserStore afterAccountDeletion = newStore(preferences);
            assertTrue(afterAccountDeletion.list().isEmpty(),
                    "deleted default account was restored");
        } finally {
            clear(preferences);
        }
    }

    private static void verifyVersion028Upgrade(Context context) throws Exception {
        SharedPreferences preferences = emptyPreferences(context, "upgrade_028");
        try {
            assertTrue(preferences.edit()
                            .putString(ACCOUNTS_KEY, "[]")
                            .putInt(BUNDLED_KEY_REVISION, BundledPublicKeys.CURRENT_REVISION)
                            .commit(),
                    "could not stage v0.2.8 account data");
            UserAccount account = requireOnlyJumbojet(newStore(preferences));
            assertTrue(account.enabled(), "upgrade default account is disabled");
            assertTrue(!account.passwordEnabled(), "upgrade default account has a password");
            assertTrue(account.publicKeyCount() == 1, "upgrade default key is missing");
        } finally {
            clear(preferences);
        }
    }

    private static void verifyExistingDisabledAccount(Context context) throws Exception {
        SharedPreferences preferences = emptyPreferences(context, "existing_disabled");
        try {
            JSONObject legacy = legacyAccount(false);
            assertTrue(preferences.edit()
                            .putString(ACCOUNTS_KEY, new JSONArray().put(legacy).toString())
                            .commit(),
                    "could not stage disabled legacy account");
            UserAccount account = requireOnlyJumbojet(newStore(preferences));
            assertTrue(!account.enabled(), "migration enabled an existing disabled account");
            assertTrue(account.passwordEnabled(), "legacy password state was not preserved");
            assertTrue(account.publicKeyCount() == 1,
                    "pending key migration did not seed the existing account");
        } finally {
            clear(preferences);
        }
    }

    private static void verifyDeletedKeyOnExistingAccount(Context context) throws Exception {
        SharedPreferences preferences = emptyPreferences(context, "existing_deleted_key");
        try {
            JSONObject legacy = legacyAccount(true);
            assertTrue(preferences.edit()
                            .putString(ACCOUNTS_KEY, new JSONArray().put(legacy).toString())
                            .putInt(BUNDLED_KEY_REVISION, BundledPublicKeys.CURRENT_REVISION)
                            .commit(),
                    "could not stage existing account with a removed key");
            UserAccount account = requireOnlyJumbojet(newStore(preferences));
            assertTrue(account.enabled(), "migration disabled an existing account");
            assertTrue(account.passwordEnabled(), "legacy password state was not preserved");
            assertTrue(account.publicKeyCount() == 0, "deleted key was restored");
        } finally {
            clear(preferences);
        }
    }

    private static void verifySettingPasswordEnablesPasswordLogin(Context context)
            throws Exception {
        SharedPreferences preferences = emptyPreferences(context, "set_password");
        char[] password = "PocketSSH migration test password".toCharArray();
        try {
            UserStore users = newStore(preferences);
            users.changePassword("jumbojet", password);
            UserAccount account = requireOnlyJumbojet(users);
            assertTrue(account.passwordEnabled(), "setting a password did not enable it");
            assertTrue(users.authenticate("jumbojet", new String(password)),
                    "newly set password did not authenticate");
        } finally {
            Arrays.fill(password, '\0');
            clear(preferences);
        }
    }

    private static JSONObject legacyAccount(boolean enabled) throws Exception {
        byte[] salt = new byte[16];
        byte[] hash = new byte[32];
        return new JSONObject()
                .put("username", "jumbojet")
                .put("enabled", enabled)
                .put("createdAt", 1L)
                .put("iterations", 210_000)
                .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .put("hash", Base64.encodeToString(hash, Base64.NO_WRAP))
                .put("publicKeys", new JSONArray());
    }

    private static UserStore newStore(SharedPreferences preferences) {
        return new UserStore(preferences, new SecureRandom());
    }

    private static UserAccount requireOnlyJumbojet(UserStore users) {
        List<UserAccount> accounts = users.list();
        assertTrue(accounts.size() == 1, "expected exactly one account");
        UserAccount account = accounts.get(0);
        assertTrue("jumbojet".equals(account.username()), "unexpected default username");
        return account;
    }

    private static SharedPreferences emptyPreferences(Context context, String suffix) {
        SharedPreferences preferences = context.getSharedPreferences(
                "pocket_ssh_default_account_test_" + suffix,
                Context.MODE_PRIVATE);
        clear(preferences);
        return preferences;
    }

    private static void clear(SharedPreferences preferences) {
        if (!preferences.edit().clear().commit()) {
            throw new IllegalStateException("could not clear migration test data");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
