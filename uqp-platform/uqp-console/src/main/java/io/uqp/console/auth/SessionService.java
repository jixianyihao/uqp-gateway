package io.uqp.console.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Stateless console sessions. The cookie value is a JWT (HS256, subject = account, exp = expiry) signed under a key
 * derived from the active master key, so every console replica accepts every other replica's cookies. The cookie only
 * proves who signed in; what he may do (platform admin, or admin of which tenants) is read again on every request, so
 * a removed tenant admin loses access at once.
 */
public final class SessionService
{
    public static final String COOKIE_NAME = "uqp_console_session";
    public static final String KEY_LABEL = "uqp-console-session";
    public static final Duration TTL = Duration.ofHours(8);

    public record Session(String account, Instant expiresAt) {}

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

    /** A new session for an account that has already proven who it is. */
    public Session start(String account)
    {
        return new Session(account, clock.instant().truncatedTo(ChronoUnit.SECONDS).plus(TTL));
    }

    public String encode(Session session)
    {
        return JWT.create()
                .withSubject(session.account())
                .withExpiresAt(session.expiresAt())
                .sign(Algorithm.HMAC256(key.get()));
    }

    /** The session in a cookie value, if the signature is right and it has not expired. */
    public Optional<Session> verify(String cookieValue)
    {
        if (cookieValue == null || cookieValue.isEmpty()) {
            return Optional.empty();
        }
        // build(Clock) is java-jwt's way to verify against another clock (tests).
        JWTVerifier verifier = ((JWTVerifier.BaseVerification) JWT.require(Algorithm.HMAC256(key.get()))
                .withClaimPresence("sub")
                .withClaimPresence("exp"))
                .build(clock);
        try {
            DecodedJWT jwt = verifier.verify(cookieValue);
            String account = jwt.getSubject();
            return account == null || account.isBlank() ? Optional.empty() : Optional.of(new Session(account, jwt.getExpiresAtAsInstant()));
        }
        catch (JWTVerificationException e) {
            // Malformed, signed with another key, tampered with or expired: not a session we issued.
            return Optional.empty();
        }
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
