package io.uqp.console.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.ConsoleConfig.OidcConfig;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Standard OIDC Authorization Code + PKCE ({@code S256}) authentication handler for standalone {@code uqp-console}.
 * Stores PKCE/nonce/state in a short-lived HMAC-signed {@code HttpOnly} cookie so multi-replica console deployments
 * work without Redis and are protected against OIDC Login CSRF.
 */
public final class ConsoleOidcService
{
    public static final String STATE_COOKIE_NAME = "uqp_console_oidc_state";
    private static final SecureRandom RNG = new SecureRandom();
    private static final long STATE_TTL_MS = 300_000L;
    private static final int MAX_CONSUMED_STATES = 4096;

    public record LoginAttempt(String authorizeUrl, String setCookieHeader) {}

    public record CallbackOutcome(String account, String redirectAfter) {}

    private record PendingState(String codeVerifier, String nonce, String redirectUri, String redirectAfter, long expiresAtMs) {}

    private final OidcConfig config;
    private final SsoClient sso;
    private final HttpClient http;
    private final Supplier<byte[]> stateKey;
    private final ConcurrentHashMap<String, Long> consumedStates = new ConcurrentHashMap<>();

    public ConsoleOidcService(OidcConfig config, SsoClient sso, HttpClient http)
    {
        this(config, sso, http, randomFallbackKey());
    }

    public ConsoleOidcService(OidcConfig config, SsoClient sso, HttpClient http, Supplier<byte[]> stateKey)
    {
        this.config = config == null ? OidcConfig.DEFAULT : config;
        this.sso = sso;
        this.http = http;
        this.stateKey = stateKey != null ? stateKey : randomFallbackKey();
    }

    private static Supplier<byte[]> randomFallbackKey()
    {
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        return () -> raw;
    }

    public boolean isEnabled()
    {
        return config.enabled();
    }

    public boolean allowTokenLogin()
    {
        return config.allowTokenLogin();
    }

    public LoginAttempt beginLoginAttempt(String fallbackOrigin, String redirectAfter)
    {
        if (!isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        long now = System.currentTimeMillis();
        long expiresAtMs = now + STATE_TTL_MS;
        String state = randomUrlSafe(24);
        String nonce = randomUrlSafe(24);
        String codeVerifier = randomUrlSafe(48);
        String codeChallenge = pkceS256(codeVerifier);
        String redirectUri = resolveRedirectUri(fallbackOrigin);
        String safeNext = sanitizeRedirect(redirectAfter);

        String cookieJwt = JWT.create()
                .withClaim("st", state)
                .withClaim("cv", codeVerifier)
                .withClaim("nn", nonce)
                .withClaim("ru", redirectUri)
                .withClaim("nx", safeNext)
                .withExpiresAt(Instant.ofEpochMilli(expiresAtMs))
                .sign(Algorithm.HMAC256(stateKey.get()));
        String setCookie = STATE_COOKIE_NAME + "=" + cookieJwt
                + "; Max-Age=300; Path=/api/v1/auth/oidc; HttpOnly; SameSite=Lax"
                + (redirectUri.startsWith("https://") ? "; Secure" : "");

        String sep = config.authorizeUrl().contains("?") ? "&" : "?";
        String authorizeUrl = config.authorizeUrl() + sep
                + "response_type=code"
                + "&client_id=" + enc(config.clientId())
                + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc(config.scopes())
                + "&state=" + enc(state)
                + "&nonce=" + enc(nonce)
                + "&code_challenge=" + enc(codeChallenge)
                + "&code_challenge_method=S256";
        return new LoginAttempt(authorizeUrl, setCookie);
    }

    public String beginLogin(String fallbackOrigin, String redirectAfter)
    {
        return beginLoginAttempt(fallbackOrigin, redirectAfter).authorizeUrl();
    }

    public static String clearStateCookieHeader()
    {
        return STATE_COOKIE_NAME + "=; Max-Age=0; Path=/api/v1/auth/oidc; HttpOnly; SameSite=Lax";
    }

    public CallbackOutcome handleCallback(String code, String state, String stateCookie)
    {
        if (!isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new ApiException(400, "OIDC_INVALID_CALLBACK", "OIDC 回调缺少 code 或 state 参数");
        }
        PendingState pending = verifyAndConsumeState(state.trim(), stateCookie);

        StringBuilder form = new StringBuilder();
        form.append("grant_type=authorization_code")
                .append("&code=").append(enc(code.trim()))
                .append("&redirect_uri=").append(enc(pending.redirectUri()))
                .append("&client_id=").append(enc(config.clientId()))
                .append("&code_verifier=").append(enc(pending.codeVerifier()));
        if (config.clientSecret() != null && !config.clientSecret().isBlank()) {
            form.append("&client_secret=").append(enc(config.clientSecret()));
        }

        HttpResponse<String> tokenResp;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(config.tokenUrl()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8))
                    .build();
            tokenResp = http.send(req, HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 1024L * 1024));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "OIDC_INTERRUPTED", "OIDC 换票请求被中断");
        }
        catch (IOException e) {
            throw new ApiException(502, "OIDC_UNREACHABLE", "无法连接 OIDC Token 端点");
        }
        if (tokenResp.statusCode() != 200) {
            throw ApiException.unauthorized("OIDC_TOKEN_EXCHANGE_FAILED",
                    "OIDC 授权码换取 Token 失败（HTTP " + tokenResp.statusCode() + "）");
        }

        JsonNode tok = Json.tryParse(tokenResp.body());
        if (tok == null) {
            throw ApiException.unauthorized("OIDC_BAD_RESPONSE", "OIDC Token 响应格式无效");
        }
        String accessToken = tok.path("access_token").asText("").trim();
        String idToken = tok.path("id_token").asText("").trim();
        if (!idToken.isEmpty()) {
            try {
                DecodedJWT decoded = JWT.decode(idToken);
                String nonceClaim = decoded.getClaim("nonce").asString();
                if (nonceClaim == null || nonceClaim.isBlank() || !nonceClaim.equals(pending.nonce())) {
                    throw ApiException.unauthorized("OIDC_NONCE_MISMATCH", "OIDC id_token nonce 缺失或不匹配");
                }
            }
            catch (ApiException e) {
                throw e;
            }
            catch (Exception e) {
                throw ApiException.unauthorized("OIDC_INVALID_ID_TOKEN", "OIDC 返回的 id_token 格式无效");
            }
        }
        if (accessToken.isEmpty()) {
            throw ApiException.unauthorized("OIDC_NO_ACCESS_TOKEN", "OIDC 未返回 access_token");
        }

        SsoClient.Introspection result;
        try {
            result = sso.introspect(accessToken);
        }
        catch (IOException e) {
            throw new ApiException(502, "SSO_UNAVAILABLE", "统一登录服务暂时连不上，请稍后再试");
        }
        if (!result.active() || result.account() == null || result.account().isBlank()) {
            throw ApiException.unauthorized("BAD_TOKEN", "OIDC 换取的访问凭证无效或已过期");
        }
        return new CallbackOutcome(result.account(), pending.redirectAfter());
    }

    private PendingState verifyAndConsumeState(String state, String stateCookie)
    {
        if (stateCookie == null || stateCookie.isBlank()) {
            throw ApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 缺失或已过期，请重新发起登录");
        }
        DecodedJWT jwt;
        try {
            jwt = JWT.require(Algorithm.HMAC256(stateKey.get())).build().verify(stateCookie.trim());
        }
        catch (JWTVerificationException e) {
            throw ApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 无效或已过期，请重新发起登录");
        }
        String cookieState = jwt.getClaim("st").asString();
        String codeVerifier = jwt.getClaim("cv").asString();
        String nonce = jwt.getClaim("nn").asString();
        String redirectUri = jwt.getClaim("ru").asString();
        String redirectAfter = jwt.getClaim("nx").asString();
        Instant exp = jwt.getExpiresAtAsInstant();
        long now = System.currentTimeMillis();
        if (cookieState == null || !MessageDigest.isEqual(cookieState.getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8))
                || codeVerifier == null || codeVerifier.isBlank()
                || nonce == null || nonce.isBlank()
                || redirectUri == null || redirectUri.isBlank()
                || exp == null || exp.toEpochMilli() <= now) {
            throw ApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 无效或已过期，请重新发起登录");
        }
        if (consumedStates.size() >= MAX_CONSUMED_STATES) {
            consumedStates.entrySet().removeIf(e -> e.getValue() <= now);
            if (consumedStates.size() >= MAX_CONSUMED_STATES) {
                var it = consumedStates.keySet().iterator();
                if (it.hasNext()) {
                    consumedStates.remove(it.next());
                }
            }
        }
        if (consumedStates.putIfAbsent(state, exp.toEpochMilli()) != null) {
            throw ApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 已被使用，请重新发起登录");
        }
        return new PendingState(codeVerifier, nonce, redirectUri, sanitizeRedirect(redirectAfter), exp.toEpochMilli());
    }

    public Map<String, Object> configPayload()
    {
        return Map.of("oidcEnabled", isEnabled(), "allowTokenLogin", allowTokenLogin());
    }

    private String resolveRedirectUri(String fallbackOrigin)
    {
        if (config.redirectUri() != null && !config.redirectUri().isBlank()) {
            return config.redirectUri();
        }
        return (fallbackOrigin == null ? "" : fallbackOrigin.replaceAll("/+$", "")) + "/api/v1/auth/oidc/callback";
    }

    public static String sanitizeRedirect(String redirectAfter)
    {
        if (redirectAfter != null
                && redirectAfter.startsWith("/")
                && !redirectAfter.startsWith("//")
                && !redirectAfter.contains("\\")
                && redirectAfter.chars().noneMatch(Character::isISOControl)) {
            return redirectAfter;
        }
        return "/ui/";
    }

    static String pkceS256(String codeVerifier)
    {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomUrlSafe(int bytes)
    {
        byte[] buf = new byte[bytes];
        RNG.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static String enc(String s)
    {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
