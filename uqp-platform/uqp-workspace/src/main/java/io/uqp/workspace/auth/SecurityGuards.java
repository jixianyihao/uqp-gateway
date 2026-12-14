package io.uqp.workspace.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.javalin.http.Context;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.support.WorkspaceMetrics;
import redis.clients.jedis.UnifiedJedis;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Production HTTP edge security controls:
 * <ul>
 *   <li>Explicit CSRF {@code Origin}/{@code Referer}/{@code Sec-Fetch-Site} verification on cookie-authenticated mutating requests.</li>
 *   <li>Redis sliding-window login rate limiting returning HTTP 429 {@code RATE_LIMITED} with {@code Retry-After}.</li>
 * </ul>
 */
public final class SecurityGuards
{
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final String RL_PREFIX = "ws:rl:login:";

    private record WindowCount(long windowMinute, AtomicInteger count) {}

    private final boolean csrfEnforceOrigin;
    private final int loginRateLimitPerMin;
    private final boolean trustProxyHeaders;
    private final UnifiedJedis redis;
    private final WorkspaceMetrics metrics;
    private final Cache<String, WindowCount> fallbackLimiter = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(2))
            .build();

    public SecurityGuards(boolean csrfEnforceOrigin, int loginRateLimitPerMin, UnifiedJedis redis, WorkspaceMetrics metrics)
    {
        this(csrfEnforceOrigin, loginRateLimitPerMin, false, redis, metrics);
    }

    public SecurityGuards(
            boolean csrfEnforceOrigin,
            int loginRateLimitPerMin,
            boolean trustProxyHeaders,
            UnifiedJedis redis,
            WorkspaceMetrics metrics)
    {
        this.csrfEnforceOrigin = csrfEnforceOrigin;
        this.loginRateLimitPerMin = Math.max(1, loginRateLimitPerMin);
        this.trustProxyHeaders = trustProxyHeaders;
        this.redis = redis;
        this.metrics = metrics;
    }

    public String resolveClientIp(Context ctx)
    {
        if (trustProxyHeaders) {
            String xri = ctx.header("X-Real-IP");
            if (xri != null && !xri.isBlank()) {
                return xri.trim();
            }
        }
        return ctx.ip();
    }

    /**
     * Javalin before-handler enforcing Origin/Referer same-host checks on mutating API calls.
     */
    public void verifyCsrf(Context ctx)
    {
        if (!csrfEnforceOrigin) {
            return;
        }
        String method = ctx.method().name();
        if (!MUTATING_METHODS.contains(method)) {
            return;
        }
        String path = ctx.path();
        if (!path.startsWith("/ws/api/") && !path.startsWith("/api/")) {
            return;
        }
        // Enterprise OA approval webhook uses HMAC-SHA256 signature verification, not browser cookies.
        if ("/ws/api/v1/approvals/oa-callback".equals(path)) {
            return;
        }
        String secFetchSite = ctx.header("Sec-Fetch-Site");
        if (secFetchSite != null && "cross-site".equalsIgnoreCase(secFetchSite.trim())) {
            blockCsrf("检测到跨站 Sec-Fetch-Site 请求，已被 CSRF 防护拦截");
        }
        String origin = ctx.header("Origin");
        String referer = ctx.header("Referer");
        String source = (origin != null && !origin.isBlank()) ? origin.trim()
                : ((referer != null && !referer.isBlank()) ? referer.trim() : null);
        if (source == null) {
            boolean hasCookie = ctx.cookie(WorkspaceAuth.COOKIE_NAME) != null;
            String authHdr = ctx.header("Authorization");
            boolean hasBearer = authHdr != null && authHdr.regionMatches(true, 0, "Bearer ", 0, 7);
            if (hasCookie && !hasBearer) {
                blockCsrf("基于 Cookie 的写请求缺少 Origin/Referer 头，已被 CSRF 防护拦截");
            }
            return;
        }
        if ("null".equalsIgnoreCase(source)) {
            blockCsrf("请求 Origin 为 null，拒绝跨站写入");
        }
        String expectedHost = effectiveHost(ctx);
        String sourceHost = extractHostPort(source);
        if (sourceHost == null || expectedHost == null || !hostsMatch(expectedHost, sourceHost)) {
            blockCsrf("检测到跨站 Origin/Referer（" + sourceHost + " ≠ " + expectedHost + "），已被 CSRF 防护拦截");
        }
    }

    /**
     * Enforces per-client-IP login rate limit (requests per 60s window).
     */
    public void checkLoginRateLimit(Context ctx, String clientIp)
    {
        String keyIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        long current;
        if (redis != null) {
            try {
                long minute = System.currentTimeMillis() / 60_000L;
                String key = RL_PREFIX + keyIp + ":" + minute;
                current = redis.incr(key);
                if (current == 1L) {
                    redis.expire(key, 65);
                }
            }
            catch (RuntimeException e) {
                current = incrementFallback(keyIp);
            }
        }
        else {
            current = incrementFallback(keyIp);
        }
        if (current > loginRateLimitPerMin) {
            if (metrics != null) {
                metrics.recordSecurityBlock("rate_limit");
            }
            ctx.header("Retry-After", "60");
            throw new WorkspaceApiException(429, "RATE_LIMITED",
                    "登录请求过于频繁（超过每分钟 " + loginRateLimitPerMin + " 次上限），请 60 秒后重试");
        }
    }

    private long incrementFallback(String keyIp)
    {
        long minute = System.currentTimeMillis() / 60_000L;
        WindowCount wc = fallbackLimiter.asMap().compute(keyIp, (_, prev) ->
                (prev == null || prev.windowMinute() != minute) ? new WindowCount(minute, new AtomicInteger(0)) : prev);
        return wc.count().incrementAndGet();
    }

    private void blockCsrf(String message)
    {
        if (metrics != null) {
            metrics.recordSecurityBlock("csrf");
        }
        throw WorkspaceApiException.forbidden("CSRF_ORIGIN_MISMATCH", message);
    }

    private String effectiveHost(Context ctx)
    {
        if (trustProxyHeaders) {
            String xfHost = ctx.header("X-Forwarded-Host");
            if (xfHost != null && !xfHost.isBlank()) {
                return xfHost.split(",")[0].trim().toLowerCase(Locale.ROOT);
            }
        }
        String host = ctx.header("Host");
        return host == null ? null : host.trim().toLowerCase(Locale.ROOT);
    }

    private static String extractHostPort(String url)
    {
        try {
            URI u = URI.create(url);
            if (u.getHost() == null) return null;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort();
            return port > 0 ? host + ":" + port : host;
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean hostsMatch(String expectedHostPort, String actualHostPort)
    {
        if (expectedHostPort.equalsIgnoreCase(actualHostPort)) {
            return true;
        }
        // Handle default ports (443 / 80) omitted by browser Origin header
        return stripDefaultPort(expectedHostPort).equalsIgnoreCase(stripDefaultPort(actualHostPort));
    }

    private static String stripDefaultPort(String hostPort)
    {
        if (hostPort.endsWith(":443")) return hostPort.substring(0, hostPort.length() - 4);
        if (hostPort.endsWith(":80")) return hostPort.substring(0, hostPort.length() - 3);
        return hostPort;
    }
}
