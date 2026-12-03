package io.uqp.console;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * Signs RS256 service-account JWTs with the console private key ({@code <kid>.key}, PEM: PKCS#8 or PKCS#1, unencrypted)
 * and records their metadata in {@code uqp_sa_token}. The token text itself is never stored.
 */
public final class ServiceTokenService
{
    /** The console's own service account; the gateway's management endpoints admit only this subject. */
    public static final String CONSOLE_ACCOUNT = "svc_uqp_console";

    public record IssuedToken(String jti, String account, String workload, String level, Instant expiresAt, String token) {}

    private final Path signKeyDir;
    private final String activeKid;
    private volatile RSAPrivateKey privateKey;

    public ServiceTokenService(Path signKeyDir, String activeKid)
    {
        this.signKeyDir = signKeyDir;
        this.activeKid = activeKid;
        this.privateKey = loadPrivateKey();
    }

    /**
     * Signs a token for a service account and records it, inside the caller's transaction.
     * The workload goes into both {@code workload} and {@code wl}: the serving gateway checks {@code wl}
     * (UqpAuthService#authenticateServiceToken) so that only SERVING accounts can use the website entry.
     */
    public IssuedToken issue(Handle handle, String account, String workload, String level, long ttlSeconds, String note)
    {
        String jti = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(ttlSeconds);
        String jwt = JWT.create()
                .withKeyId(activeKid)
                .withIssuer("uqp-console")
                .withAudience("uqp-gateway")
                .withSubject(account)
                .withJWTId(jti)
                .withClaim("workload", workload)
                .withClaim("wl", workload)
                .withClaim("level", level)
                .withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(expiresAt))
                .sign(Algorithm.RSA256(null, privateKey()));

        handle.createUpdate("""
                        INSERT INTO uqp_sa_token (jti, account, level, issued_at, expires_at, note)
                        VALUES (:jti, :account, :level, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC',
                                (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + (:ttl * INTERVAL '1 second'), :note)
                        """)
                .bind("jti", jti)
                .bind("account", account)
                .bind("level", level)
                .bind("ttl", ttlSeconds)
                .bind("note", note == null ? "" : note)
                .execute();
        return new IssuedToken(jti, account, workload, level, expiresAt, jwt);
    }

    /** Marks a token revoked; false when it does not exist or was already revoked. */
    public boolean revoke(Handle handle, String jti)
    {
        return handle.createUpdate("UPDATE uqp_sa_token SET revoked_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC' WHERE jti = :jti AND revoked_at IS NULL")
                .bind("jti", jti)
                .execute() > 0;
    }

    /** A 5-minute JWT for the console's own calls to the gateway's management endpoints. */
    public String signConsoleAdminToken()
    {
        Instant now = Instant.now();
        return JWT.create()
                .withKeyId(activeKid)
                .withIssuer("uqp-console")
                .withAudience("uqp-gateway")
                .withSubject(CONSOLE_ACCOUNT)
                .withJWTId("console-adm-" + UUID.randomUUID())
                .withClaim("workload", "CONSOLE")
                .withClaim("level", "trusted")
                .withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(now.plusSeconds(300)))
                .sign(Algorithm.RSA256(null, privateKey()));
    }

    private RSAPrivateKey privateKey()
    {
        RSAPrivateKey key = privateKey;
        if (key == null) {
            key = loadPrivateKey();
            privateKey = key;
        }
        return key;
    }

    private RSAPrivateKey loadPrivateKey()
    {
        Path file = signKeyDir.resolve(activeKid + ".key");
        try {
            if (readPrivateKey(file) instanceof RSAPrivateKey rsa) {
                return rsa;
            }
            throw new IllegalStateException(file + " is not an RSA key; service-account tokens are signed RS256");
        }
        catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Failed loading console RSA private key " + activeKid, e);
        }
    }

    /** The first private key in a PEM file (PKCS#8 {@code PRIVATE KEY} or a traditional key pair such as PKCS#1). */
    private static PrivateKey readPrivateKey(Path file)
            throws IOException
    {
        JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8);
                PEMParser parser = new PEMParser(reader)) {
            for (Object item = parser.readObject(); item != null; item = parser.readObject()) {
                if (item instanceof PrivateKeyInfo info) {
                    return converter.getPrivateKey(info);
                }
                if (item instanceof PEMKeyPair pair) {
                    return converter.getKeyPair(pair).getPrivate();
                }
            }
        }
        throw new IOException("No unencrypted private key in " + file);
    }
}
