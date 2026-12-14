package io.uqp.console.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;
import io.uqp.console.auth.SessionService.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionServiceTest
{
    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final Instant T0 = Instant.parse("2026-12-01T08:00:00.250Z");
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private static SessionService service(Instant now, byte[] key, Set<String> admins)
    {
        return new SessionService(() -> key, admins, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static SessionService service(Instant now)
    {
        return service(now, KEY, Set.of("vip_admin"));
    }

    @Test
    void signedCookieVerifiesUntilItExpires()
    {
        SessionService s = service(T0);
        Session session = s.start("vip_admin");
        assertEquals(Instant.parse("2026-12-01T16:00:00Z"), session.expiresAt(), "8 hours, whole seconds");

        String cookie = s.encode(session);
        DecodedJWT jwt = JWT.decode(cookie);
        assertEquals("HS256", jwt.getAlgorithm());
        assertEquals("vip_admin", jwt.getSubject());
        assertEquals(session.expiresAt(), jwt.getExpiresAtAsInstant());

        assertEquals(Optional.of(session), s.verify(cookie));
        assertEquals(Optional.of(session), service(session.expiresAt().minusSeconds(1)).verify(cookie));
        assertEquals(Optional.empty(), service(session.expiresAt()).verify(cookie), "expired at the expiry instant");
        assertEquals(Optional.empty(), service(session.expiresAt().plus(Duration.ofDays(1))).verify(cookie));
    }

    @Test
    void anotherReplicaWithTheSameMasterKeyAcceptsTheCookie()
    {
        String cookie = service(T0).encode(service(T0).start("vip_admin"));
        SessionService otherReplica = new SessionService(KEY::clone, Set.of("vip_admin"), Clock.fixed(T0, ZoneOffset.UTC));
        assertTrue(otherReplica.verify(cookie).isPresent());
        // Modest clock skew (replica slightly behind issuer) is tolerated on iat, while far-future iat is rejected.
        SessionService slightlyBehind = new SessionService(KEY::clone, Set.of("vip_admin"), Clock.fixed(T0.minusSeconds(5), ZoneOffset.UTC));
        assertTrue(slightlyBehind.verify(cookie).isPresent());
        SessionService farBehind = new SessionService(KEY::clone, Set.of("vip_admin"), Clock.fixed(T0.minusSeconds(120), ZoneOffset.UTC));
        assertEquals(Optional.empty(), farBehind.verify(cookie));
    }

    @Test
    void rejectsLegacyWorkspaceCookieEvenWithTheSameSigningKey()
    {
        String legacy = JWT.create().withSubject("vip_admin").withIssuedAt(T0).withExpiresAt(T0.plusSeconds(60))
                .withJWTId("workspace-session").sign(Algorithm.HMAC256(KEY));
        assertTrue(service(T0).verify(legacy).isEmpty());
    }

    @Test
    void cookieSignedWithAnotherKeyIsRejected()
    {
        byte[] otherKey = "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8);
        String cookie = service(T0, otherKey, Set.of("vip_admin")).encode(new Session("vip_admin", T0.plusSeconds(60)));
        assertEquals(Optional.empty(), service(T0).verify(cookie));
    }

    @Test
    void changingTheAccountOrTheExpiryBreaksTheSignature()
    {
        SessionService s = service(T0, KEY, Set.of("vip_admin", "alice"));
        String cookie = s.encode(s.start("alice"));
        String[] parts = cookie.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertTrue(payload.contains("\"alice\""), payload);

        String otherAccount = B64URL.encodeToString(payload.replace("\"alice\"", "\"vip_admin\"").getBytes(StandardCharsets.UTF_8));
        assertEquals(Optional.empty(), s.verify(parts[0] + "." + otherAccount + "." + parts[2]));
        long exp = JWT.decode(cookie).getExpiresAtAsInstant().getEpochSecond();
        String later = B64URL.encodeToString(payload.replace(Long.toString(exp), Long.toString(exp + 3600)).getBytes(StandardCharsets.UTF_8));
        assertEquals(Optional.empty(), s.verify(parts[0] + "." + later + "." + parts[2]));
        // Flip the first character: every bit of it is significant (the last one carries padding bits).
        char first = parts[2].charAt(0);
        String flipped = (first == 'A' ? 'B' : 'A') + parts[2].substring(1);
        assertEquals(Optional.empty(), s.verify(parts[0] + "." + parts[1] + "." + flipped));
        // An unsigned token is not accepted either.
        String none = B64URL.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(Optional.empty(), s.verify(none + "." + parts[1] + "."));
    }

    @Test
    void malformedValuesAreRejected()
    {
        SessionService s = service(T0);
        String noExpiry = JWT.create().withSubject("vip_admin").sign(Algorithm.HMAC256(KEY));
        String noAccount = JWT.create().withExpiresAt(T0.plusSeconds(60)).sign(Algorithm.HMAC256(KEY));
        for (String bad : new String[] {null, "", "abc", "a.b", "a.b.c", "a.b.c.d", "dmlw.notanumber.c2ln", "!!!.1.???", "dmlw.99999999999999999999.c2ln",
                "x".repeat(2000), noExpiry, noAccount}) {
            assertEquals(Optional.empty(), s.verify(bad), "value: " + bad);
        }
    }

    @Test
    void theCookieProvesOnlyWhoSignedInAndTheRolesAreReadOnEveryRequest()
    {
        SessionService signer = service(T0, KEY, Set.of("vip_admin", "bob"));
        String bobs = signer.encode(signer.start("bob"));
        assertTrue(signer.verify(bobs).isPresent());
        // Same key, bob is no platform admin any more: the cookie still says who he is; whether he may do anything is
        // decided per request (ConsoleUsers), so a tenant admin keeps working and a removed one is refused at once.
        assertEquals(Optional.of("bob"), service(T0).verify(bobs).map(Session::account));
        assertFalse(service(T0).isPlatformAdmin("bob"));
        assertTrue(service(T0).isPlatformAdmin("vip_admin"));
        assertFalse(service(T0).isPlatformAdmin(null));
    }

    @Test
    void cookieHeadersCarryTheRequiredAttributes()
    {
        SessionService s = service(T0);
        String header = s.setCookieHeader(s.start("vip_admin"));
        assertTrue(header.startsWith(SessionService.COOKIE_NAME + "="));
        assertTrue(header.contains("; Max-Age=28800"));
        assertTrue(header.contains("; Path=/"));
        assertTrue(header.contains("; HttpOnly"));
        assertTrue(header.contains("; SameSite=Strict"));
        assertTrue(header.contains("; Secure"), "the console is HTTPS only");
        assertEquals("uqp_console_session=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Strict", SessionService.clearCookieHeader());
    }

    @Test
    void guardAcceptsOnlyTheSessionCookieForAdminsAndTokensForInternalCallers(@TempDir Path dir)
            throws Exception
    {
        Files.writeString(dir.resolve("serving"), "serving-secret");
        Files.writeString(dir.resolve("adapter"), "adapter-secret");
        SessionService s = service(T0);
        AccessGuard guard = new AccessGuard(s, new InternalTokens(dir, Clock.fixed(T0, ZoneOffset.UTC)),
                account -> new ConsoleUser(account, s.isPlatformAdmin(account), Set.of()));

        String cookie = s.encode(s.start("vip_admin"));
        assertEquals(Optional.of("vip_admin"), guard.user(cookie).map(ConsoleUser::account));
        assertTrue(guard.user(cookie).orElseThrow().platformAdmin());
        assertEquals(Set.of(), guard.internalCallers(null));

        assertEquals(Optional.empty(), guard.user("serving-secret"), "an internal token is never a console user");
        assertEquals(Set.of(InternalTokens.Caller.SERVING), guard.internalCallers("Bearer serving-secret"));
        assertEquals(Set.of(InternalTokens.Caller.ADAPTER), guard.internalCallers("Bearer adapter-secret"));
        assertEquals(Set.of(), guard.internalCallers("Bearer serving-secret-not"));
        assertEquals(Set.of(), guard.internalCallers("Bearer " + cookie), "a session cookie is no internal token");

        assertEquals(Optional.empty(), guard.user("dmlwX2FkbWlu.9999999999.AAAA"));
        assertEquals(Optional.empty(), guard.user(null));
    }

    @Test
    void sessionIncludesIssuedAtAndGuardHonorsPersonRevocation(@TempDir Path dir)
    {
        SessionService s = service(T0);
        Session earlier = s.start("vip_admin");
        assertEquals(Instant.parse("2026-12-01T08:00:00Z"), earlier.issuedAt());

        SessionService laterService = service(T0.plusSeconds(120));
        Session later = laterService.start("vip_admin");
        assertEquals(Instant.parse("2026-12-01T08:02:00Z"), later.issuedAt());

        String earlierCookie = s.encode(earlier);
        DecodedJWT jwt = JWT.decode(earlierCookie);
        assertEquals(earlier.issuedAt(), jwt.getIssuedAtAsInstant());

        Instant revokedBefore = T0.plusSeconds(60);
        AccessGuard guard = new AccessGuard(laterService, new InternalTokens(dir, Clock.fixed(T0.plusSeconds(120), ZoneOffset.UTC)),
                account -> new ConsoleUser(account, laterService.isPlatformAdmin(account), Set.of()),
                session -> session.issuedAt() == null || !session.issuedAt().isAfter(revokedBefore));
        assertEquals(Optional.empty(), guard.user(earlierCookie), "session issued before revoked_before must be rejected");
        assertEquals(Optional.of("vip_admin"), guard.user(laterService.encode(later)).map(ConsoleUser::account));
    }
}
