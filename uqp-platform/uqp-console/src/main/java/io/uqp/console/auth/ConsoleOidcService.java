package io.uqp.console.auth;

import com.auth0.jwt.JWT;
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
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standard OIDC Authorization Code + PKCE ({@code S256}) authentication handler for standalone {@code uqp-console}.
 */
public final class ConsoleOidcService
{
    private static final SecureRandom RNG = new SecureRandom();
    private static final long STATE_TTL_MS = 300_000L;
    private static final int MAX_PENDING_STATES = 4096;

    public record CallbackOutcome(String account, String redirectAfter) {}

    private record PendingState(String codeVerifier, String nonce, String redirectUri, String redirectAfter, long expiresAtMs) {}

    private final OidcConfig config;
    private final SsoClient sso;
    private final HttpClient http;
    private final ConcurrentHashMap<String, PendingState> states = new ConcurrentHashMap<>();

    public ConsoleOidcService(OidcConfig config, SsoClient sso, HttpClient http)
    {
        this.config = config == null ? OidcConfig.DEFAULT : config;
        this.sso = sso;
        this.http = http;
    }

    public boolean isEnabled()
    {
        return config.enabled();
    }

    public boolean allowTokenLogin()
    {
        return config.allowTokenLogin();
    }

    public String beginLogin(String fallbackOrigin, String redirectAfter)
    {
        if (!isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        long now = System.currentTimeMillis();
        if (states.size() >= MAX_PENDING_STATES) {
            states.entrySet().removeIf(e -> e.getValue().expiresAtMs() <= now);
        }
        String state = randomUrlSafe(24);
        String nonce = randomUrlSafe(24);
        String codeVerifier = randomUrlSafe(48);
        String codeChallenge = pkceS256(codeVerifier);
        String redirectUri = resolveRedirectUri(fallbackOrigin);
        String safeNext = sanitizeRedirect(redirectAfter);

        states.put(state, new PendingState(codeVerifier, nonce, redirectUri, safeNext, now + STATE_TTL_MS));

        String sep = config.authorizeUrl().contains("?") ? "&" : "?";
        return config.authorizeUrl() + sep
                + "response_type=code"
                + "&client_id=" + enc(config.clientId())
                + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc(config.scopes())
                + "&state=" + enc(state)
                + "&nonce=" + enc(nonce)
                + "&code_challenge=" + enc(codeChallenge)
                + "&code_challenge_method=S256";
    }

    public CallbackOutcome handleCallback(String code, String state)
    {
        if (!isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new ApiException(400, "OIDC_INVALID_CALLBACK", "OIDC 回调缺少 code 或 state 参数");
        }
        PendingState pending = states.remove(state);
        if (pending == null || pending.expiresAtMs() <= System.currentTimeMillis()) {
            throw ApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 无效或已过期，请重新发起登录");
        }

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
            tokenResp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "OIDC_INTERRUPTED", "OIDC 换票请求被中断");
        }
        catch (IOException e) {
            throw new ApiException(502, "OIDC_UNREACHABLE", "无法连接 OIDC Token 端点：" + e.getMessage());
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
