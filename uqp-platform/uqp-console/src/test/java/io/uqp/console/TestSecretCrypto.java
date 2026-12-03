package io.uqp.console;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestSecretCrypto
{
    @Test
    void testAesGcmEncryptDecryptAndTamperReject(@TempDir Path dir)
            throws Exception
    {
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        Files.writeString(dir.resolve("v1.key"), Base64.getEncoder().encodeToString(rawKey), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("active-version"), "1", StandardCharsets.UTF_8);

        SecretCrypto crypto = new SecretCrypto(dir);
        assertEquals(1, crypto.activeKeyVersion());

        String secret = "{\"jdbcUrl\":\"jdbc:mysql://db:3306/biz\",\"password\":\"s3cr3t\"}";
        byte[] ct = crypto.encrypt(secret, 1);
        assertEquals(secret, crypto.decrypt(ct, 1));

        // Flip a byte -> GCM authentication tag must reject
        ct[ct.length - 1] ^= 0x01;
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(ct, 1));
    }

    @Test
    void derivedKeysAreStablePerMasterKeyAndLabel(@TempDir Path dir)
            throws Exception
    {
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        Files.writeString(dir.resolve("v1.key"), Base64.getEncoder().encodeToString(rawKey), StandardCharsets.UTF_8);

        byte[] sessionKey = new SecretCrypto(dir).deriveKey("uqp-console-session");
        assertEquals(32, sessionKey.length);
        // A second replica with the same master key derives the same session key.
        assertArrayEquals(sessionKey, new SecretCrypto(dir).deriveKey("uqp-console-session"));
        assertFalse(Arrays.equals(sessionKey, new SecretCrypto(dir).deriveKey("another-purpose")));
        assertFalse(Arrays.equals(sessionKey, rawKey), "the master key itself is never used directly");
    }

    private static void writeKey(Path dir, int version)
            throws Exception
    {
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        Files.writeString(dir.resolve("v" + version + ".key"), Base64.getEncoder().encodeToString(rawKey), StandardCharsets.UTF_8);
    }

    @Test
    void activeVersionIsReadStrictly(@TempDir Path dir)
            throws Exception
    {
        SecretCrypto crypto = new SecretCrypto(dir);
        assertEquals(1, crypto.activeKeyVersion(), "no file: version 1, as the first bundle wrote it");
        Files.writeString(dir.resolve("active-version"), " 2\n", StandardCharsets.UTF_8);
        assertEquals(2, crypto.activeKeyVersion());
        for (String bad : new String[] {"two", "0", "-1", ""}) {
            Files.writeString(dir.resolve("active-version"), bad, StandardCharsets.UTF_8);
            // A broken value must not silently encrypt new credentials with an old key.
            assertThrows(IllegalStateException.class, crypto::activeKeyVersion, bad);
        }
    }

    @Test
    void reencryptionMovesACredentialToTheActiveKeyUnchanged(@TempDir Path dir)
            throws Exception
    {
        writeKey(dir, 1);
        writeKey(dir, 2);
        Files.writeString(dir.resolve("active-version"), "2", StandardCharsets.UTF_8);
        SecretCrypto crypto = new SecretCrypto(dir);
        String secret = "{\"jdbcUrl\":\"jdbc:mysql://db:3306/biz\",\"password\":\"s3cr3t\"}";
        byte[] old = crypto.encrypt(secret, 1);

        byte[] fresh = SecretReencryption.reencrypt(crypto, old, 1, crypto.activeKeyVersion());
        assertEquals(secret, crypto.decrypt(fresh, 2));
        // Once re-encrypted, the old key is no longer needed to read it.
        Files.delete(dir.resolve("v1.key"));
        assertEquals(secret, new SecretCrypto(dir).decrypt(fresh, 2));
        assertThrows(IllegalStateException.class, () -> new SecretCrypto(dir).decrypt(old, 1));
    }
}
