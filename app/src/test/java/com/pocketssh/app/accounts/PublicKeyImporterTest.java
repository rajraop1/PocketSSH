package com.pocketssh.app.accounts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.junit.Test;

import net.i2p.crypto.eddsa.EdDSASecurityProvider;
import net.i2p.crypto.eddsa.spec.EdDSAGenParameterSpec;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;

public final class PublicKeyImporterTest {
    @Test
    public void parsesRsaPublicKeyWithCommentAndTrailingNewline() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(
                PublicKeyEntry.toString(pair.getPublic()) + " macbook\n");

        assertEquals("ssh-rsa", parsed.keyType());
        assertEquals("macbook", parsed.suggestedLabel());
        assertTrue(KeyUtils.compareKeys(pair.getPublic(), parsed.publicKey()));
    }

    @Test
    public void parsesEcdsaP256PublicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();

        PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(
                PublicKeyEntry.toString(pair.getPublic()));

        assertEquals("ecdsa-sha2-nistp256", parsed.keyType());
        assertEquals("ECDSA P-256 key", parsed.suggestedLabel());
        assertTrue(KeyUtils.compareKeys(pair.getPublic(), parsed.publicKey()));
    }

    @Test
    public void patchedProviderParsesEd25519PublicKey() throws Exception {
        assertTrue(SecurityUtils.isEDDSACurveSupported());
        KeyPairGenerator generator = KeyPairGenerator.getInstance(
                "EdDSA", new EdDSASecurityProvider());
        generator.initialize(new EdDSAGenParameterSpec("Ed25519"));
        KeyPair pair = generator.generateKeyPair();

        PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(
                PublicKeyEntry.toString(pair.getPublic()) + " mac-ed25519");

        assertEquals("ssh-ed25519", parsed.keyType());
        assertEquals("mac-ed25519", parsed.suggestedLabel());
        assertTrue(KeyUtils.compareKeys(pair.getPublic(), parsed.publicKey()));
    }

    @Test
    public void rejectsRsaKeysBelow2048Bits() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        String publicKey = PublicKeyEntry.toString(generator.generateKeyPair().getPublic());

        expectRejected(publicKey, "at least 2048 bits");
    }

    @Test
    public void rejectsAuthorizedKeysOptionsBecauseTheyCannotBeEnforced() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String publicKey = PublicKeyEntry.toString(generator.generateKeyPair().getPublic());

        expectRejected("no-port-forwarding " + publicKey, "options are not supported");
    }

    @Test
    public void rejectsPrivateKeyMaterial() {
        expectRejected(
                "-----BEGIN OPENSSH PRIVATE KEY-----\nnot-a-key",
                "private key");
    }

    @Test
    public void rejectsMoreThanOneKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String publicKey = PublicKeyEntry.toString(generator.generateKeyPair().getPublic());

        expectRejected(publicKey + "\n" + publicKey, "one public key at a time");
    }

    @Test
    public void normalizesAndBoundsFriendlyLabels() {
        assertEquals("My Mac", PublicKeyImporter.normalizeLabel("  My\nMac  ", "fallback"));
        assertEquals("fallback", PublicKeyImporter.normalizeLabel("   ", "fallback"));
        expectLabelRejected("x".repeat(81));
    }

    private static void expectRejected(String input, String expectedMessagePart) {
        try {
            PublicKeyImporter.parse(input);
            fail("Expected the key to be rejected");
        } catch (IllegalArgumentException exception) {
            assertTrue(exception.getMessage(),
                    exception.getMessage().contains(expectedMessagePart));
        }
    }

    private static void expectLabelRejected(String label) {
        try {
            PublicKeyImporter.normalizeLabel(label, "fallback");
            fail("Expected the label to be rejected");
        } catch (IllegalArgumentException exception) {
            assertTrue(exception.getMessage().contains("80 characters"));
        }
    }
}
