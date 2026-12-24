package com.pocketssh.app.accounts;

import java.util.Objects;

/** Immutable public-key credential attached to one Pocket SSH account. */
public final class UserPublicKey {
    private final String id;
    private final String label;
    private final String keyType;
    private final String fingerprint;
    private final String encodedKey;
    private final long createdAtMillis;

    UserPublicKey(
            String id,
            String label,
            String keyType,
            String fingerprint,
            String encodedKey,
            long createdAtMillis) {
        this.id = Objects.requireNonNull(id, "id");
        this.label = Objects.requireNonNull(label, "label");
        this.keyType = Objects.requireNonNull(keyType, "keyType");
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
        this.encodedKey = Objects.requireNonNull(encodedKey, "encodedKey");
        this.createdAtMillis = createdAtMillis;
    }

    public String id() {
        return id;
    }

    public String label() {
        return label;
    }

    public String keyType() {
        return keyType;
    }

    public String fingerprint() {
        return fingerprint;
    }

    String encodedKey() {
        return encodedKey;
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }
}
