package io.uqp.workspace.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.OidcConfig;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import redis.clients.jedis.UnifiedJedis;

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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standard OIDC Authorization Code + PKCE ({@code S256}) authentication handler for {@code uqp-workspace}.
 * Stores single-use {@code state}, {@code nonce}, and {@code code_verifier} in Redis (with in-memory test fallback)
 * to support multi-replica HA callbacks cleanly.
 */
public final class OidcAuthService
{
    private static final SecureRandom RNG = new SecureRandom();
    private static final String STATE_PREFIX = "ws:oidc:state:";
    private static final long STATE_TTL_SEC = 300L;

    public record OAuthProfile(String issuer, String sub, String clientId, String displayName, String email) {}

    public record CallbackOutcome(AuthenticatedUser user, String redirectAfter, OAuthProfile profile)
    {
        public CallbackOutcome(AuthenticatedUser user, String redirectAfter)
        {
            this(user, redirectAfter, null);
        }
    }

    private final OidcConfig config;
    private final WorkspaceAuth auth;
    private final UnifiedJedis redis;
    private final HttpClient http;
    private final ConcurrentHashMap<String, String> fallbackState = new ConcurrentHashMap<>();

    public OidcAuthService(OidcConfig config, WorkspaceAuth auth, UnifiedJedis redis, HttpClient http)
    {
        this.config = config == null ? OidcConfig.DEFAULT : config;
        this.auth = auth;
        this.redis = redis;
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
            throw WorkspaceApiException.badRequest("OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        String state = randomUrlSafe(24);
        String nonce = randomUrlSafe(24);
        String codeVerifier = randomUrlSafe(48);
        String codeChallenge = pkceS256(codeVerifier);
        String redirectUri = resolveRedirectUri(fallbackOrigin);
        String safeNext = (redirectAfter != null
                && redirectAfter.startsWith("/")
                && !redirectAfter.startsWith("//")
                && !redirectAfter.contains("\\")
                && redirectAfter.chars().noneMatch(Character::isISOControl))
                ? redirectAfter : "/";

        Map<String, String> stored = new LinkedHashMap<>();
        stored.put("codeVerifier", codeVerifier);
        stored.put("nonce", nonce);
        stored.put("redirectUri", redirectUri);
        stored.put("redirectAfter", safeNext);
        saveState(state, WorkspaceJson.write(stored));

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
            throw WorkspaceApiException.badRequest("OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw WorkspaceApiException.badRequest("OIDC_INVALID_CALLBACK", "OIDC 回调缺少 code 或 state 参数");
        }
        String rawState = consumeState(state);
        if (rawState == null || rawState.isBlank()) {
            throw WorkspaceApiException.unauthorized("OIDC_INVALID_STATE", "OIDC 登录 state 无效或已过期，请重新发起登录");
        }
        JsonNode st = WorkspaceJson.tryParse(rawState);
        String codeVerifier = st.path("codeVerifier").asText("");
        String expectedNonce = st.path("nonce").asText("");
        String redirectUri = st.path("redirectUri").asText("");
        String redirectAfter = st.path("redirectAfter").asText("/");

        // Exchange Authorization Code + PKCE verifier at token endpoint
        StringBuilder form = new StringBuilder();
        form.append("grant_type=authorization_code")
                .append("&code=").append(enc(code.trim()))
                .append("&redirect_uri=").append(enc(redirectUri))
                .append("&client_id=").append(enc(config.clientId()))
                .append("&code_verifier=").append(enc(codeVerifier));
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
            throw new WorkspaceApiException(502, "OIDC_INTERRUPTED", "OIDC 换票请求被中断");
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "OIDC_UNREACHABLE", "无法连接 OIDC Token 端点：" + e.getMessage());
        }
        if (tokenResp.statusCode() != 200) {
            throw WorkspaceApiException.unauthorized("OIDC_TOKEN_EXCHANGE_FAILED",
                    "OIDC 授权码换取 Token 失败（HTTP " + tokenResp.statusCode() + "）");
        }

        JsonNode tok = WorkspaceJson.tryParse(tokenResp.body());
        if (tok == null) {
            throw WorkspaceApiException.unauthorized("OIDC_BAD_RESPONSE", "OIDC Token 响应格式无效");
        }
        String accessToken = tok.path("access_token").asText("").trim();
        String idToken = tok.path("id_token").asText("").trim();
        String issuer = config.issuerUrl() == null || config.issuerUrl().isBlank() ? "corp-oidc" : config.issuerUrl();
        String sub = "";
        String displayName = "";
        String email = "";
        if (!idToken.isEmpty()) {
            try {
                DecodedJWT decoded = JWT.decode(idToken);
                String nonceClaim = decoded.getClaim("nonce").asString();
                if (expectedNonce != null && !expectedNonce.isBlank()
                        && (nonceClaim == null || nonceClaim.isBlank() || !nonceClaim.equals(expectedNonce))) {
                    throw WorkspaceApiException.unauthorized("OIDC_NONCE_MISMATCH", "OIDC id_token nonce 缺失或不匹配");
                }
                if (decoded.getIssuer() != null && !decoded.getIssuer().isBlank()) {
                    issuer = decoded.getIssuer().trim();
                }
                if (decoded.getSubject() != null && !decoded.getSubject().isBlank()) {
                    sub = decoded.getSubject().trim();
                }
                String nameClaim = decoded.getClaim("name").asString();
                String prefClaim = decoded.getClaim("preferred_username").asString();
                displayName = (nameClaim != null && !nameClaim.isBlank()) ? nameClaim.trim()
                        : ((prefClaim != null && !prefClaim.isBlank()) ? prefClaim.trim() : "");
                String emailClaim = decoded.getClaim("email").asString();
                if (emailClaim != null && !emailClaim.isBlank()) {
                    email = emailClaim.trim();
                }
            }
            catch (WorkspaceApiException e) {
                throw e;
            }
            catch (Exception e) {
                throw WorkspaceApiException.unauthorized("OIDC_INVALID_ID_TOKEN", "OIDC 返回的 id_token 格式无效");
            }
        }
        if (accessToken.isEmpty()) {
            throw WorkspaceApiException.unauthorized("OIDC_NO_ACCESS_TOKEN", "OIDC 未返回 access_token");
        }
        if ((displayName.isEmpty() || email.isEmpty()) && config.userinfoUrl() != null && !config.userinfoUrl().isBlank()) {
            try {
                HttpRequest uiReq = HttpRequest.newBuilder(URI.create(config.userinfoUrl()))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer " + accessToken)
                        .header("Accept", "application/json")
                        .GET()
                        .build();
                HttpResponse<String> uiResp = http.send(uiReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (uiResp.statusCode() == 200) {
                    JsonNode ui = WorkspaceJson.tryParse(uiResp.body());
                    if (ui != null && ui.isObject()) {
                        if (sub.isEmpty() && !ui.path("sub").asText("").isBlank()) sub = ui.path("sub").asText("").trim();
                        if (displayName.isEmpty()) {
                            String n = ui.path("name").asText("").trim();
                            displayName = !n.isEmpty() ? n : ui.path("preferred_username").asText("").trim();
                        }
                        if (email.isEmpty() && !ui.path("email").asText("").isBlank()) {
                            email = ui.path("email").asText("").trim();
                        }
                    }
                }
            }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            catch (Exception ignored) {
                // Best-effort OIDC UserInfo enrichment; never blocks verified SSO login.
            }
        }

        AuthenticatedUser user = auth.loginWithSsoToken(accessToken);
        OAuthProfile profile = new OAuthProfile(
                issuer,
                sub.isEmpty() ? user.account() : sub,
                config.clientId() == null ? "" : config.clientId(),
                displayName.isEmpty() ? user.account() : displayName,
                email);
        return new CallbackOutcome(user, redirectAfter, profile);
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

    private String resolveRedirectUri(String fallbackOrigin)
    {
        if (config.redirectUri() != null && !config.redirectUri().isBlank()) {
            return config.redirectUri();
        }
        return (fallbackOrigin == null ? "" : fallbackOrigin.replaceAll("/+$", "")) + "/ws/api/v1/auth/oidc/callback";
    }

    private void saveState(String state, String json)
    {
        if (redis != null) {
            redis.setex(STATE_PREFIX + state, STATE_TTL_SEC, json);
        }
        else {
            fallbackState.put(state, json);
        }
    }

    private String consumeState(String state)
    {
        if (redis != null) {
            return redis.getDel(STATE_PREFIX + state);
        }
        return fallbackState.remove(state);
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
