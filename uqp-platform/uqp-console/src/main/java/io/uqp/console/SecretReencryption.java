package io.uqp.console;

import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Master-key rotation (LLD 8.4): after a new key version becomes active, every stored credential still encrypted
 * under an older version is re-encrypted under the active one. Runs at startup (the rotation procedure restarts the
 * console). The credential and its secret version stay the same, so adapters do not rebuild their pools. Several
 * replicas may run it at once: each row is only replaced if it is still the one that was read.
 * When it logs that no credential is left on an older version, the old key file can be removed.
 */
public final class SecretReencryption
{
    private static final Logger log = LoggerFactory.getLogger(SecretReencryption.class);

    record Stored(String cid, String usage, int keyVersion, int secretVersion, byte[] ciphertext) {}

    /** What one run did. */
    public record Outcome(int activeVersion, int reencrypted, int failed) {}

    private SecretReencryption() {}

    public static Outcome run(Jdbi jdbi, SecretCrypto crypto)
    {
        int active = crypto.activeKeyVersion();
        List<Stored> stale = jdbi.withHandle(h -> h.createQuery("""
                        SELECT cid, usage_type, key_version, secret_version, ciphertext
                        FROM uqp_datasource_secret WHERE key_version <> :active ORDER BY cid, usage_type
                        """)
                .bind("active", active)
                .map((rs, _) -> new Stored(rs.getString("cid"), rs.getString("usage_type"), rs.getInt("key_version"),
                        rs.getInt("secret_version"), rs.getBytes("ciphertext")))
                .list());
        int done = 0;
        int failed = 0;
        for (Stored s : stale) {
            byte[] fresh;
            try {
                fresh = reencrypt(crypto, s.ciphertext(), s.keyVersion(), active);
            }
            catch (RuntimeException e) {
                failed++;
                log.error("Cannot re-encrypt the credential of cid={} usage={} (key version {}): {}", s.cid(), s.usage(), s.keyVersion(), e.toString());
                continue;
            }
            // updated_at is kept: the credential itself did not change.
            done += jdbi.withHandle(h -> h.createUpdate("""
                            UPDATE uqp_datasource_secret
                            SET key_version = :active, ciphertext = :fresh, updated_at = updated_at
                            WHERE cid = :cid AND usage_type = :usage AND key_version = :old AND secret_version = :sv
                            """)
                    .bind("active", active)
                    .bind("fresh", fresh)
                    .bind("cid", s.cid())
                    .bind("usage", s.usage())
                    .bind("old", s.keyVersion())
                    .bind("sv", s.secretVersion())
                    .execute());
        }
        if (stale.isEmpty()) {
            log.info("Every stored credential is encrypted with master key version {}", active);
        }
        else {
            log.info("Re-encrypted {} stored credential(s) with master key version {}; {} could not be read (see errors above)",
                    done, active, failed);
        }
        return new Outcome(active, done, failed);
    }

    /** The same plaintext encrypted under another key version. */
    static byte[] reencrypt(SecretCrypto crypto, byte[] ciphertext, int fromVersion, int toVersion)
    {
        return crypto.encrypt(crypto.decrypt(ciphertext, fromVersion), toVersion);
    }
}
