package com.pocketssh.app.accounts;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Versioned public keys enrolled once for explicitly named app-managed accounts. */
final class BundledPublicKeys {
    static final int CURRENT_REVISION = 1;
    static final int DEFAULT_ACCOUNT_CURRENT_REVISION = 1;
    static final String TARGET_USERNAME = "jumbojet";

    private static final String JUMBOJET_KEY_ID =
            "cc585019-83f6-4e1a-9ad8-c518640910ac";
    private static final String JUMBOJET_OPENSSH_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIASmmEmU7wyflWI6wD1PdLisPxWa/"
                    + "JWDK/6UIZLkM+Xm rj@SandboxHost-639206206959012096";
    private static final List<Seed> SEEDS = createSeeds();

    private BundledPublicKeys() {
    }

    /** Returns every current seed for a newly created target account. */
    static List<Seed> forNewAccount(String rawUsername) {
        return isTarget(rawUsername) ? SEEDS : Collections.emptyList();
    }

    /** Returns true only while the separate one-time default-account migration is pending. */
    static boolean shouldProvisionDefaultAccount(
            int completedRevision, boolean targetAccountExists) {
        return completedRevision < DEFAULT_ACCOUNT_CURRENT_REVISION
                && !targetAccountExists;
    }

    /**
     * Returns only missing seeds introduced after the last completed migration.
     *
     * <p>A removed key stays removed because a completed revision is never replayed.
     */
    static List<Seed> missingForMigration(
            String rawUsername, int completedRevision, List<String> existingEncodedKeys) {
        if (!isTarget(rawUsername) || completedRevision >= CURRENT_REVISION) {
            return Collections.emptyList();
        }
        Set<String> existing = new HashSet<>(existingEncodedKeys);
        List<Seed> missing = new ArrayList<>();
        for (Seed seed : SEEDS) {
            if (seed.introducedRevision() > completedRevision
                    && !existing.contains(seed.encodedKey())) {
                missing.add(seed);
            }
        }
        return Collections.unmodifiableList(missing);
    }

    private static boolean isTarget(String rawUsername) {
        String username = rawUsername == null
                ? ""
                : rawUsername.trim().toLowerCase(Locale.US);
        return TARGET_USERNAME.equals(username);
    }

    private static List<Seed> createSeeds() {
        PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(JUMBOJET_OPENSSH_KEY);
        Seed seed = new Seed(
                JUMBOJET_KEY_ID,
                "Included: " + parsed.suggestedLabel(),
                parsed.keyType(),
                parsed.fingerprint(),
                parsed.encodedKey(),
                1);
        return Collections.singletonList(seed);
    }

    /** Immutable data used to create an ordinary, removable per-user key record. */
    static final class Seed {
        private final String id;
        private final String label;
        private final String keyType;
        private final String fingerprint;
        private final String encodedKey;
        private final int introducedRevision;

        private Seed(
                String id,
                String label,
                String keyType,
                String fingerprint,
                String encodedKey,
                int introducedRevision) {
            this.id = id;
            this.label = label;
            this.keyType = keyType;
            this.fingerprint = fingerprint;
            this.encodedKey = encodedKey;
            this.introducedRevision = introducedRevision;
        }

        String id() {
            return id;
        }

        String label() {
            return label;
        }

        String keyType() {
            return keyType;
        }

        String fingerprint() {
            return fingerprint;
        }

        String encodedKey() {
            return encodedKey;
        }

        int introducedRevision() {
            return introducedRevision;
        }
    }
}
