package io.uqp.console;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AES-256-GCM envelope encryption for {@code uqp_datasource_secret}.
 * Keys are loaded from K8s Secret directory {@code /etc/uqp/master-key/v<N>.key}.
 */
public final class SecretCrypto
{
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    private final Path keyDir;
    private final SecureRandom random = new SecureRandom();
    private final Map<Integer, SecretKey> keyCache = new ConcurrentHashMap<>();

    public SecretCrypto(Path keyDir)
    {
        this.keyDir = keyDir;
    }

    /**
     * The key version new credentials are encrypted with: {@code active-version} in the key directory, or 1 when the
     * file is absent. An unreadable value is an error, never a silent fallback to another key.
     */
    public int activeKeyVersion()
    {
        Path p = keyDir.resolve("active-version");
        if (!Files.isRegularFile(p)) {
            return 1;
        }
        String text;
        try {
            text = Files.readString(p, StandardCharsets.UTF_8).trim();
        }
        catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot read the master key's active-version file " + p, e);
        }
        try {
            int version = Integer.parseInt(text);
            if (version > 0) {
                return version;
            }
        }
        catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalStateException("The master key's active-version must be a positive number, got '" + text + "'");
    }

    public byte[] encrypt(String plaintext, int keyVersion)
    {
        try {
            SecretKey key = loadKey(keyVersion);
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.allocate(IV_LEN + ct.length);
            buf.put(iv);
            buf.put(ct);
            return buf.array();
        }
        catch (Exception e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    public String decrypt(byte[] blob, int keyVersion)
    {
        try {
            if (blob == null || blob.length <= IV_LEN) {
                throw new IllegalArgumentException("Invalid ciphertext blob");
            }
            SecretKey key = loadKey(keyVersion);
            byte[] iv = new byte[IV_LEN];
            System.arraycopy(blob, 0, iv, 0, IV_LEN);
            byte[] ct = new byte[blob.length - IV_LEN];
            System.arraycopy(blob, IV_LEN, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        }
        catch (Exception e) {
            throw new IllegalStateException("AES-GCM decryption failed for keyVersion=" + keyVersion, e);
        }
    }

    /**
     * A sub-key for another purpose, HMAC-SHA256(active master key, label), so that every console replica with the
     * same master key derives the same value (used to sign console sessions).
     */
    public byte[] deriveKey(String label)
    {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(loadKey(activeKeyVersion()).getEncoded(), "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        }
        catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed deriving key for " + label, e);
        }
    }

    private SecretKey loadKey(int version)
    {
        return keyCache.computeIfAbsent(version, v -> {
            try {
                Path p = keyDir.resolve("v" + v + ".key");
                String b64 = Files.readString(p, StandardCharsets.UTF_8).trim();
                byte[] raw = Base64.getDecoder().decode(b64);
                return new SecretKeySpec(raw, "AES");
            }
            catch (Exception e) {
                throw new IllegalStateException("Failed loading master key v" + v, e);
            }
        });
    }
}
