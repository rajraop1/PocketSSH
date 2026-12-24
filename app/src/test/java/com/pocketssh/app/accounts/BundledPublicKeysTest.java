package com.pocketssh.app.accounts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

public final class BundledPublicKeysTest {
    @Test
    public void exactEd25519KeyIsConfiguredForJumbojetOnly() {
        List<BundledPublicKeys.Seed> seeds =
                BundledPublicKeys.forNewAccount(" JUMBOJET ");

        assertEquals(1, seeds.size());
        BundledPublicKeys.Seed seed = seeds.get(0);
        assertEquals("ssh-ed25519", seed.keyType());
        assertEquals(
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIASmmEmU7wyflWI6wD1PdLisPxWa/"
                        + "JWDK/6UIZLkM+Xm",
                seed.encodedKey());
        assertEquals(
                "SHA256:rR7Jd7USM4H3i99M61IMfxFDm51Z+7DvbE0ShGjwAbo",
                seed.fingerprint());
        assertEquals(
                "Included: rj@SandboxHost-639206206959012096",
                seed.label());
        assertTrue(BundledPublicKeys.forNewAccount("someone_else").isEmpty());
    }

    @Test
    public void firstMigrationAddsMissingKeyButDoesNotDuplicateExistingKey() {
        BundledPublicKeys.Seed seed =
                BundledPublicKeys.forNewAccount("jumbojet").get(0);

        assertEquals(1, BundledPublicKeys.missingForMigration(
                "jumbojet", 0, Collections.emptyList()).size());
        assertTrue(BundledPublicKeys.missingForMigration(
                "jumbojet", 0, Collections.singletonList(seed.encodedKey())).isEmpty());
    }

    @Test
    public void completedMigrationDoesNotResurrectDeletedKey() {
        assertTrue(BundledPublicKeys.missingForMigration(
                "jumbojet",
                BundledPublicKeys.CURRENT_REVISION,
                Collections.emptyList()).isEmpty());
    }

    @Test
    public void migrationNeverSeedsAnotherUsername() {
        assertTrue(BundledPublicKeys.missingForMigration(
                "rj", 0, Collections.emptyList()).isEmpty());
    }

    @Test
    public void defaultAccountPolicyCoversFreshInstallAndVersion028Upgrade() {
        assertTrue(BundledPublicKeys.shouldProvisionDefaultAccount(0, false));
        assertTrue(BundledPublicKeys.shouldProvisionDefaultAccount(
                BundledPublicKeys.DEFAULT_ACCOUNT_CURRENT_REVISION - 1, false));
    }

    @Test
    public void defaultAccountPolicyPreservesExistingOrDeletedAccount() {
        assertFalse(BundledPublicKeys.shouldProvisionDefaultAccount(0, true));
        assertFalse(BundledPublicKeys.shouldProvisionDefaultAccount(
                BundledPublicKeys.DEFAULT_ACCOUNT_CURRENT_REVISION, false));
    }
}
