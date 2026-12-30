package io.uqp.console.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import io.uqp.console.db.Rows;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Signed console sessions. The cookie value is a JWT (HS256, subject = account, iat = issued time, exp = expiry)
 * signed under a key derived from the active master key, so every console replica accepts every other replica's
 * cookies. Emergency employee revocation ({@code uqp_person_revocation}) invalidates all console sessions issued at
 * or before {@code revoked_before}. What the user may do (platform admin, or admin of which tenants) is also read
 * again on every request.
 */
public final class SessionService
{
    public static final String COOKIE_NAME = "uqp_console_session";
    public static final String KEY_LABEL = "uqp-console-session";
    public static final Duration TTL = Duration.ofHours(8);
    /** Tolerates modest inter-replica clock skew / NTP adjustments on {@code iat} without loosening {@code exp}. */
    static final long ISSUED_AT_LEEWAY_SECONDS = 60;

    public record Session(String account, Instant expiresAt, Instant issuedAt)
    {
        public Session(String account, Instant expiresAt)
        {
            this(account, expiresAt, expiresAt == null ? null : expiresAt.minus(TTL));
        }
    }

    private final Supplier<byte[]> key;
    private final Set<String> admins;
    private final Clock clock;

    public SessionService(Supplier<byte[]> key, Set<String> admins, Clock clock)
    {
        this.key = key;
        this.admins = Set.copyOf(admins);
        this.clock = clock;
    }

    /** On the platform admin list (UQP_CONSOLE_ADMINS). */
    public boolean isPlatformAdmin(String account)
    {
        return account != null && admins.contains(account);
    }

    public Set<String> admins()
    {
        return admins;
    }

    public byte[] signingKey()
    {
        return key.get();
    }

    /** A new session for an account that has already proven who it is. */
    public Session start(String account)
    {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        return new Session(account, now.plus(TTL), now);
    }

    public String encode(Session session)
    {
        var builder = JWT.create()
                .withSubject(session.account())
                .withExpiresAt(session.expiresAt());
        if (session.issuedAt() != null) {
            builder.withIssuedAt(session.issuedAt());
        }
        return builder.sign(Algorithm.HMAC256(key.get()));
    }

    /** The session in a cookie value, if the signature is right and it has not expired. */
    public Optional<Session> verify(String cookieValue)
    {
        if (cookieValue == null || cookieValue.isEmpty()) {
            return Optional.empty();
        }
        // build(Clock) is java-jwt's way to verify against another clock (tests).
        // acceptIssuedAt grants clock-skew leeway on iat across replicas while keeping exp strict (0s leeway).
        JWTVerifier verifier = ((JWTVerifier.BaseVerification) JWT.require(Algorithm.HMAC256(key.get()))
                .withClaimPresence("sub")
                .withClaimPresence("exp")
                .acceptIssuedAt(ISSUED_AT_LEEWAY_SECONDS))
                .build(clock);
        try {
            DecodedJWT jwt = verifier.verify(cookieValue);
            String account = jwt.getSubject();
            // Legacy Workspace cookies shared the Console name and key, but carried a Redis session ID.
            if (account == null || account.isBlank() || jwt.getClaims().containsKey("jti")) {
                return Optional.empty();
            }
            return Optional.of(new Session(account, jwt.getExpiresAtAsInstant(), jwt.getIssuedAtAsInstant()));
        }
        catch (JWTVerificationException e) {
            // Malformed, signed with another key, tampered with or expired: not a session we issued.
            return Optional.empty();
        }
    }

    /**
     * Checks whether this session has been invalidated by an emergency person revocation
     * ({@code uqp_person_revocation.revoked_before}).
     */
    public static boolean isRevoked(Jdbi jdbi, Session session)
    {
        if (jdbi == null || session == null) {
            return false;
        }
        return jdbi.withHandle(h -> isRevoked(h, session));
    }

    public static boolean isRevoked(Handle h, Session session)
    {
        if (session == null) {
            return false;
        }
        Optional<Instant> revokedBefore = h.createQuery("SELECT revoked_before FROM uqp_person_revocation WHERE account = :a")
                .bind("a", session.account())
                .mapToMap()
                .findOne()
                .map(r -> Rows.instant(r.get("revoked_before")));
        if (revokedBefore.isPresent()) {
            Instant issuedAt = session.issuedAt();
            return issuedAt == null || !issuedAt.isAfter(revokedBefore.get());
        }
        return false;
    }

    /** The console is served over HTTPS only, so the cookie is Secure. */
    public String setCookieHeader(Session session)
    {
        return COOKIE_NAME + "=" + encode(session) + "; Max-Age=" + TTL.toSeconds() + "; Path=/; Secure; HttpOnly; SameSite=Strict";
    }

    public static String clearCookieHeader()
    {
        return COOKIE_NAME + "=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Strict";
    }
}
