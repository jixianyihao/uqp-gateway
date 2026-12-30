package io.uqp.workspace.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and verifies Workspace-only sessions with a purpose-specific signing key,
 * stores the user's enterprise SSO token encrypted with AES-256-GCM in Redis, and enforces real-time emergency
 * person revocation ({@code uqp_person_revocation}) on every request.
 */
public final class WorkspaceAuth
{
    public static final String COOKIE_NAME = "uqp_workspace_session";
    private static final String COOKIE_ATTRIBUTES = "; Path=/ws; Secure; HttpOnly; SameSite=Strict";
    public static final Duration SESSION_TTL = Duration.ofHours(8);
    private static final long IAT_LEEWAY_SECONDS = 60;
    private static final String REDIS_SSO_PREFIX = "ws:sso:";
    private static final SecureRandom RNG = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(WorkspaceAuth.class);

    public record SessionCookie(String account, String sid, Instant issuedAt, Instant expiresAt) {}

    public record AuthenticatedUser(SessionCookie cookie, IdentitySnapshot identity)
    {
        public String account()
        {
            return identity.account();
        }

        public String tenant()
        {
            return identity.tenant();
        }

        public String sid()
        {
            return cookie.sid();
        }
    }

    public record SsoIntrospection(boolean active, String account, Instant expiresAt, Instant issuedAt)
    {
        public SsoIntrospection(boolean active, String account, Instant expiresAt)
        {
            this(active, account, expiresAt, null);
        }
    }

    private final byte[] sessionHmacKey;
    private final SecretKeySpec tokenAesKey;
    private final UnifiedJedis redis;
    private final ConsoleInternalClient consoleClient;
    private final String ssoIntrospectUrl;
    private final String ssoAudience;
    private final HttpClient plainHttp;
    private final Clock clock;

    public WorkspaceAuth(
            byte[] sessionHmacKey,
            byte[] tokenCryptoRawKey,
            UnifiedJedis redis,
            ConsoleInternalClient consoleClient,
            String ssoIntrospectUrl,
            String ssoAudience,
            HttpClient plainHttp,
            Clock clock)
    {
        if (sessionHmacKey == null || sessionHmacKey.length < 16) {
            throw new IllegalArgumentException("Session HMAC key must be at least 16 bytes");
        }
        this.sessionHmacKey = deriveSessionKey(sessionHmacKey);
        // Preserve the existing encryption key for stored SSO tokens and application secrets.
        this.tokenAesKey = new SecretKeySpec(sha256(tokenCryptoRawKey != null && tokenCryptoRawKey.length >= 16
                ? tokenCryptoRawKey
                : concat(sessionHmacKey, ":uqp-workspace-sso-token".getBytes(StandardCharsets.UTF_8))), "AES");
        this.redis = redis;
        this.consoleClient = consoleClient;
        this.ssoIntrospectUrl = ssoIntrospectUrl;
        this.ssoAudience = ssoAudience;
        this.plainHttp = plainHttp;
        this.clock = clock;
    }

    private static byte[] deriveSessionKey(byte[] key)
    {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal("uqp-workspace:session:v1".getBytes(StandardCharsets.UTF_8));
        }
        catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not derive Workspace session signing key", e);
        }
    }

    public SsoIntrospection introspectSso(String rawToken)
            throws IOException
    {
        if (rawToken == null || rawToken.isBlank()) {
            return new SsoIntrospection(false, null, null);
        }
        String form = "token=" + URLEncoder.encode(rawToken.trim(), StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(ssoIntrospectUrl))
                .timeout(Duration.ofSeconds(4))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp;
        try {
            resp = plainHttp.send(req, HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 256L * 1024));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SSO introspection interrupted", e);
        }
        if (resp.statusCode() != 200) {
            throw new IOException("SSO returned HTTP " + resp.statusCode());
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        if (root == null || !root.path("active").asBoolean(false)) {
            return new SsoIntrospection(false, null, null, null);
        }
        String sub = root.path("sub").asText("").trim();
        if (sub.isEmpty()) {
            return new SsoIntrospection(false, null, null, null);
        }
        // A configured audience is mandatory on all three login surfaces, including Workspace.
        if (ssoAudience != null && !ssoAudience.isBlank()) {
            JsonNode aud = root.path("aud");
            boolean ok = false;
            if (aud.isTextual()) {
                ok = ssoAudience.equals(aud.asText());
            }
            else if (aud.isArray()) {
                for (JsonNode n : aud) {
                    if (n.isTextual() && ssoAudience.equals(n.textValue())) {
                        ok = true;
                        break;
                    }
                }
            }
            if (!ok) {
                return new SsoIntrospection(false, null, null, null);
            }
        }
        Instant exp = root.hasNonNull("exp") && root.get("exp").canConvertToLong()
                ? Instant.ofEpochSecond(root.get("exp").asLong())
                : clock.instant().plus(SESSION_TTL);
        Instant iat = root.hasNonNull("iat") && root.get("iat").canConvertToLong()
                ? Instant.ofEpochSecond(root.get("iat").asLong())
                : null;
        return new SsoIntrospection(true, sub, exp, iat);
    }

    public AuthenticatedUser loginWithSsoToken(String rawSsoToken)
    {
        SsoIntrospection intro;
        try {
            intro = introspectSso(rawSsoToken);
        }
        catch (IOException e) {
            log.warn("SSO introspection failed: {}", e.toString());
            throw new WorkspaceApiException(502, "SSO_UNAVAILABLE", "统一登录服务暂时连不上，请稍后再试");
        }
        Instant nowExact = clock.instant();
        if (!intro.active() || (intro.expiresAt() != null && !intro.expiresAt().isAfter(nowExact))) {
            throw WorkspaceApiException.unauthorized("BAD_TOKEN", "该 SSO Token 无效或已过期，请重新获取后再登录");
        }

        IdentitySnapshot identity = fetchIdentityOrFail(intro.account());
        if (identity.revokedBefore() != null && intro.issuedAt() != null
                && !intro.issuedAt().isAfter(identity.revokedBefore())) {
            throw WorkspaceApiException.unauthorized("TOKEN_REVOKED", "该 SSO Token 已被管理员紧急吊销，请重新获取新凭据后再登录");
        }
        Instant cookieIssuedAt = nowExact.truncatedTo(ChronoUnit.SECONDS);
        if (identity.revokedBefore() != null && nowExact.isAfter(identity.revokedBefore())
                && !cookieIssuedAt.isAfter(identity.revokedBefore())) {
            cookieIssuedAt = identity.revokedBefore().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        }
        Instant maxExp = cookieIssuedAt.plus(SESSION_TTL);
        Instant exp = (intro.expiresAt() != null && intro.expiresAt().isBefore(maxExp)) ? intro.expiresAt() : maxExp;
        long ttlSec = Math.max(60L, Duration.between(nowExact, exp).getSeconds());

        String sid = UUID.randomUUID().toString().replace("-", "");
        storeSsoToken(sid, rawSsoToken.trim(), ttlSec);

        SessionCookie cookie = new SessionCookie(intro.account(), sid, cookieIssuedAt, exp);
        return new AuthenticatedUser(cookie, identity);
    }

    public AuthenticatedUser authenticateCookie(String cookieValue)
    {
        SessionCookie session = verifyCookie(cookieValue)
                .orElseThrow(() -> WorkspaceApiException.unauthorized("LOGIN_REQUIRED", "请先使用企业 SSO Token 登录"));
        IdentitySnapshot identity = fetchIdentityOrFail(session.account());
        if (identity.revokedBefore() != null) {
            Instant issuedAt = session.issuedAt();
            if (issuedAt == null || !issuedAt.isAfter(identity.revokedBefore())) {
                deleteSsoToken(session.sid());
                throw WorkspaceApiException.unauthorized("TOKEN_REVOKED", "您的账号会话已被管理员紧急吊销，请重新登录");
            }
        }
        return new AuthenticatedUser(session, identity);
    }

    public String requireUserSsoToken(AuthenticatedUser user)
    {
        if (user.sid() == null || user.sid().isBlank()) {
            throw WorkspaceApiException.unauthorized("SSO_TOKEN_MISSING", "当前会话未绑定查询凭证，请退出后重新登录工作台");
        }
        String encrypted = redis.get(REDIS_SSO_PREFIX + user.sid());
        if (encrypted == null || encrypted.isBlank()) {
            throw WorkspaceApiException.unauthorized("TOKEN_EXPIRED", "您的查询登录凭证已过期，请重新登录");
        }
        try {
            return decrypt(encrypted);
        }
        catch (RuntimeException e) {
            log.warn("Failed to decrypt stored SSO token for {}: {}", user.account(), e.getMessage());
            throw WorkspaceApiException.unauthorized("TOKEN_INVALID", "登录凭证已失效，请重新登录");
        }
    }

    public void logout(String cookieValue)
    {
        verifyCookie(cookieValue).ifPresent(s -> deleteSsoToken(s.sid()));
    }

    public String encodeCookie(SessionCookie session)
    {
        var builder = JWT.create()
                .withSubject(session.account())
                .withExpiresAt(session.expiresAt())
                .withIssuedAt(session.issuedAt());
        if (session.sid() != null && !session.sid().isBlank()) {
            builder.withJWTId(session.sid());
        }
        return builder.sign(Algorithm.HMAC256(sessionHmacKey));
    }

    public Optional<SessionCookie> verifyCookie(String cookieValue)
    {
        if (cookieValue == null || cookieValue.isBlank()) {
            return Optional.empty();
        }
        JWTVerifier verifier = ((JWTVerifier.BaseVerification) JWT.require(Algorithm.HMAC256(sessionHmacKey))
                .withClaimPresence("sub")
                .withClaimPresence("exp")
                .withClaimPresence("iat")
                .withClaimPresence("jti")
                .acceptIssuedAt(IAT_LEEWAY_SECONDS))
                .build(clock);
        try {
            DecodedJWT jwt = verifier.verify(cookieValue);
            String sub = jwt.getSubject();
            String sid = jwt.getId();
            Instant issuedAt = jwt.getIssuedAtAsInstant();
            if (sub == null || sub.isBlank() || sid == null || sid.isBlank() || issuedAt == null) {
                return Optional.empty();
            }
            return Optional.of(new SessionCookie(sub, sid, issuedAt, jwt.getExpiresAtAsInstant()));
        }
        catch (JWTVerificationException e) {
            return Optional.empty();
        }
    }

    public String setCookieHeader(SessionCookie session)
    {
        long maxAge = Math.max(60L, Duration.between(clock.instant(), session.expiresAt()).getSeconds());
        return COOKIE_NAME + "=" + encodeCookie(session) + "; Max-Age=" + maxAge + COOKIE_ATTRIBUTES;
    }

    public static String clearCookieHeader()
    {
        return COOKIE_NAME + "=; Max-Age=0" + COOKIE_ATTRIBUTES;
    }

    private IdentitySnapshot fetchIdentityOrFail(String account)
    {
        try {
            return consoleClient.fetchIdentity(account);
        }
        catch (IOException e) {
            log.warn("Identity resolution via uqp-console failed for {}: {}", account, e.toString());
            throw new WorkspaceApiException(503, "AUTHZ_UNAVAILABLE", "身份与租户解析服务暂不可用，请稍后重试");
        }
    }

    private void storeSsoToken(String sid, String token, long ttlSec)
    {
        if (redis != null) {
            redis.setex(REDIS_SSO_PREFIX + sid, ttlSec, encrypt(token));
        }
    }

    private void deleteSsoToken(String sid)
    {
        if (redis != null && sid != null && !sid.isBlank()) {
            try {
                redis.del(REDIS_SSO_PREFIX + sid);
            }
            catch (RuntimeException ignored) {
            }
        }
    }

    public String encryptSecret(String plaintext)
    {
        return plaintext == null ? null : encrypt(plaintext);
    }

    public String decryptSecret(String encoded)
    {
        return (encoded == null || encoded.isBlank()) ? null : decrypt(encoded);
    }

    String encrypt(String plaintext)
    {
        try {
            byte[] iv = new byte[12];
            RNG.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, tokenAesKey, new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return Base64.getEncoder().encodeToString(combined);
        }
        catch (Exception e) {
            throw new IllegalStateException("Token encryption failed", e);
        }
    }

    String decrypt(String encoded)
    {
        try {
            byte[] combined = Base64.getDecoder().decode(encoded);
            if (combined.length < 13) {
                throw new IllegalArgumentException("ciphertext too short");
            }
            byte[] iv = new byte[12];
            byte[] ct = new byte[combined.length - 12];
            System.arraycopy(combined, 0, iv, 0, 12);
            System.arraycopy(combined, 12, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, tokenAesKey, new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        }
        catch (Exception e) {
            throw new IllegalArgumentException("Token decryption failed", e);
        }
    }

    private static byte[] sha256(byte[] in)
    {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b)
    {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
