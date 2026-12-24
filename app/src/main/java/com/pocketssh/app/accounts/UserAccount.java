package com.pocketssh.app.accounts;

import java.util.Objects;

/** Immutable SSH login account managed entirely by Pocket SSH. */
public final class UserAccount {
    private final String username;
    private final boolean enabled;
    private final boolean passwordEnabled;
    private final long createdAtMillis;
    private final int publicKeyCount;

    public UserAccount(
            String username,
            boolean enabled,
            boolean passwordEnabled,
            long createdAtMillis,
            int publicKeyCount) {
        this.username = Objects.requireNonNull(username, "username");
        this.enabled = enabled;
        this.passwordEnabled = passwordEnabled;
        this.createdAtMillis = createdAtMillis;
        this.publicKeyCount = Math.max(0, publicKeyCount);
    }

    public String username() {
        return username;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean passwordEnabled() {
        return passwordEnabled;
    }

    public boolean hasAuthenticationMethod() {
        return passwordEnabled || publicKeyCount > 0;
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }

    public int publicKeyCount() {
        return publicKeyCount;
    }
}
