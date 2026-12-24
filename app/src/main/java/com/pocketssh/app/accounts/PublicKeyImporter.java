package com.pocketssh.app.accounts;

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.keyprovider.KeyPairProvider;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.Map;

/** Parses and validates one OpenSSH public-key line from paste or QR input. */
public final class PublicKeyImporter {
    static final int MAX_INPUT_CHARACTERS = 16_384;

    private PublicKeyImporter() {
    }

    public static ParsedKey parse(String input) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Paste or scan an SSH public key");
        }
        if (value.length() > MAX_INPUT_CHARACTERS) {
            throw new IllegalArgumentException("The public key is too large");
        }
        if (value.startsWith("-----BEGIN") || value.contains("PRIVATE KEY-----")) {
            throw new IllegalArgumentException(
                    "This is a private key. Import only the matching .pub public key");
        }
        if (containsLineBreak(value)) {
            throw new IllegalArgumentException("Import one public key at a time");
        }

        AuthorizedKeyEntry entry;
        try {
            entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(value);
        } catch (RuntimeException | LinkageError exception) {
            throw new IllegalArgumentException("That is not a valid OpenSSH public key");
        }
        if (entry == null) {
            throw new IllegalArgumentException("That is not a valid OpenSSH public key");
        }
        Map<String, String> options = entry.getLoginOptions();
        if (options != null && !options.isEmpty()) {
            throw new IllegalArgumentException(
                    "authorized_keys options are not supported; import the plain .pub key");
        }
        String declaredType = entry.getKeyType();
        if (!isSupportedKeyType(declaredType)) {
            throw new IllegalArgumentException(
                    "Use an Ed25519, ECDSA, or RSA public key");
        }

        PublicKey publicKey;
        try {
            publicKey = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
        } catch (IOException | GeneralSecurityException | RuntimeException | LinkageError exception) {
            throw new IllegalArgumentException(
                    "This public key cannot be decoded on this phone");
        }
        if (publicKey == null) {
            throw new IllegalArgumentException("That public key could not be decoded");
        }

        try {
            String keyType = KeyUtils.getKeyType(publicKey);
            if (!isSupportedKeyType(keyType)) {
                throw new IllegalArgumentException(
                        "Use an Ed25519, ECDSA, or RSA public key");
            }
            int keySize = KeyUtils.getKeySize(publicKey);
            if (KeyPairProvider.SSH_RSA.equals(keyType) && keySize < 2048) {
                throw new IllegalArgumentException("RSA keys must be at least 2048 bits");
            }

            String comment = entry.getComment();
            return new ParsedKey(
                    publicKey,
                    PublicKeyEntry.toString(publicKey),
                    keyType,
                    KeyUtils.getFingerPrint(publicKey),
                    suggestedLabel(comment, keyType));
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException | LinkageError exception) {
            throw new IllegalArgumentException(
                    "This public key cannot be decoded on this phone");
        }
    }

    static PublicKey decodeStoredKey(String encodedKey) {
        try {
            return parse(encodedKey).publicKey();
        } catch (RuntimeException | LinkageError exception) {
            return null;
        }
    }

    public static String normalizeLabel(String input, String fallback) {
        String value = input == null ? "" : input.trim().replaceAll("\\s+", " ");
        if (value.isEmpty()) {
            value = fallback;
        }
        if (value.length() > 80) {
            throw new IllegalArgumentException("Key name must be 80 characters or fewer");
        }
        return value;
    }

    private static String suggestedLabel(String comment, String keyType) {
        String value = comment == null ? "" : comment.trim().replaceAll("\\s+", " ");
        if (value.length() > 80) {
            value = value.substring(0, 79) + "\u2026";
        }
        return value.isEmpty() ? friendlyType(keyType) + " key" : value;
    }

    public static String friendlyType(String keyType) {
        if (KeyPairProvider.SSH_ED25519.equals(keyType)) {
            return "Ed25519";
        }
        if (KeyPairProvider.SSH_RSA.equals(keyType)) {
            return "RSA";
        }
        if (KeyPairProvider.ECDSA_SHA2_NISTP256.equals(keyType)) {
            return "ECDSA P-256";
        }
        if (KeyPairProvider.ECDSA_SHA2_NISTP384.equals(keyType)) {
            return "ECDSA P-384";
        }
        if (KeyPairProvider.ECDSA_SHA2_NISTP521.equals(keyType)) {
            return "ECDSA P-521";
        }
        return keyType;
    }

    private static boolean isSupportedKeyType(String keyType) {
        return KeyPairProvider.SSH_ED25519.equals(keyType)
                || KeyPairProvider.SSH_RSA.equals(keyType)
                || KeyPairProvider.ECDSA_SHA2_NISTP256.equals(keyType)
                || KeyPairProvider.ECDSA_SHA2_NISTP384.equals(keyType)
                || KeyPairProvider.ECDSA_SHA2_NISTP521.equals(keyType);
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
    }

    public static final class ParsedKey {
        private final PublicKey publicKey;
        private final String encodedKey;
        private final String keyType;
        private final String fingerprint;
        private final String suggestedLabel;

        private ParsedKey(
                PublicKey publicKey,
                String encodedKey,
                String keyType,
                String fingerprint,
                String suggestedLabel) {
            this.publicKey = publicKey;
            this.encodedKey = encodedKey;
            this.keyType = keyType;
            this.fingerprint = fingerprint;
            this.suggestedLabel = suggestedLabel;
        }

        PublicKey publicKey() {
            return publicKey;
        }

        String encodedKey() {
            return encodedKey;
        }

        public String keyType() {
            return keyType;
        }

        public String fingerprint() {
            return fingerprint;
        }

        public String suggestedLabel() {
            return suggestedLabel;
        }
    }
}
