package io.uqp.console.api;

import io.uqp.console.ConsoleMetrics;
import io.uqp.console.auth.ConsoleOidcService;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.SessionService;
import io.uqp.console.auth.SessionService.Session;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Response;
import io.uqp.console.http.Router;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import static io.uqp.console.http.Router.Access.PUBLIC;

/**
 * Console login with an enterprise SSO token: {@code POST/GET/DELETE /api/v1/session}. Platform admins and the admins
 * of at least one tenant may sign in. Besides the account, the session answer says what the caller may do (platform
 * admin, and the tenants he may see), how soon a saved change reaches the gateways and which offset the gateways read
 * time windows in, so the pages can say so without hard-coding either.
 */
public final class SessionHandler
{
    private static final Logger log = LoggerFactory.getLogger(SessionHandler.class);
    private static final int DEFAULT_MAX_LOGIN_ATTEMPTS = 20;
    private static final long WINDOW_MS = 60_000L;
    private static final int DEFAULT_MAX_TRACKED_IPS = 4096;

    private record IpLastSeen(String ip, long lastTs) {}

    private final SessionService sessions;
    private final ConsoleUsers users;
    private final SsoClient sso;
    private final int reloadSeconds;
    private final ZoneOffset dayOffset;
    private final ConsoleMetrics metrics;
    private final Clock clock;
    private final int maxLoginAttempts;
    private final int maxTrackedIps;
    private final Predicate<Session> revokedCheck;
    private final ConsoleOidcService oidc;
    private final ConcurrentHashMap<String, Deque<Long>> attemptsByIp = new ConcurrentHashMap<>();

    public SessionHandler(SessionService sessions, ConsoleUsers users, SsoClient sso, int reloadSeconds, ZoneOffset dayOffset)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, null, Clock.systemUTC(), DEFAULT_MAX_LOGIN_ATTEMPTS, DEFAULT_MAX_TRACKED_IPS, _ -> false);
    }

    public SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, Clock.systemUTC(), DEFAULT_MAX_LOGIN_ATTEMPTS, DEFAULT_MAX_TRACKED_IPS, _ -> false);
    }

    public SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Jdbi jdbi)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, Clock.systemUTC(), DEFAULT_MAX_LOGIN_ATTEMPTS, DEFAULT_MAX_TRACKED_IPS,
                s -> SessionService.isRevoked(jdbi, s), null);
    }

    public SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Jdbi jdbi,
            ConsoleOidcService oidc)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, Clock.systemUTC(), DEFAULT_MAX_LOGIN_ATTEMPTS, DEFAULT_MAX_TRACKED_IPS,
                s -> SessionService.isRevoked(jdbi, s), oidc);
    }

    public SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Clock clock,
            int maxLoginAttempts)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, clock, maxLoginAttempts, DEFAULT_MAX_TRACKED_IPS, _ -> false);
    }

    public SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Clock clock,
            int maxLoginAttempts,
            Predicate<Session> revokedCheck)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, clock, maxLoginAttempts, DEFAULT_MAX_TRACKED_IPS, revokedCheck);
    }

    SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Clock clock,
            int maxLoginAttempts,
            int maxTrackedIps,
            Predicate<Session> revokedCheck)
    {
        this(sessions, users, sso, reloadSeconds, dayOffset, metrics, clock, maxLoginAttempts, maxTrackedIps, revokedCheck, null);
    }

    SessionHandler(
            SessionService sessions,
            ConsoleUsers users,
            SsoClient sso,
            int reloadSeconds,
            ZoneOffset dayOffset,
            ConsoleMetrics metrics,
            Clock clock,
            int maxLoginAttempts,
            int maxTrackedIps,
            Predicate<Session> revokedCheck,
            ConsoleOidcService oidc)
    {
        this.sessions = sessions;
        this.users = users;
        this.sso = sso;
        this.reloadSeconds = reloadSeconds;
        this.dayOffset = dayOffset;
        this.metrics = metrics;
        this.clock = clock;
        this.maxLoginAttempts = maxLoginAttempts;
        this.maxTrackedIps = maxTrackedIps;
        this.revokedCheck = revokedCheck == null ? _ -> false : revokedCheck;
        this.oidc = oidc;
    }

    public void register(Router router)
    {
        router.post("/api/v1/session", PUBLIC, this::login)
                .get("/api/v1/session", PUBLIC, this::current)
                .delete("/api/v1/session", PUBLIC, this::logout)
                .get("/api/v1/auth/config", PUBLIC, this::authConfig)
                .get("/api/v1/auth/oidc/login", PUBLIC, this::oidcLogin)
                .get("/api/v1/auth/oidc/callback", PUBLIC, this::oidcCallback);
    }

    private record LoginInput(
            @NotBlank(message = "token不能为空")
            @Size(max = 8192, message = "token最多 8192 个字符")
            String token) {}

    private Object login(Request req)
            throws IOException
    {
        enforceRateLimit(req.ip());
        if (oidc != null && !oidc.allowTokenLogin()) {
            throw ApiException.forbidden("TOKEN_LOGIN_DISABLED", "管理员已禁用直接粘贴 Token 登录，请使用企业 OIDC 单点登录");
        }
        String token = Validation.bind(req.json(), LoginInput.class).token();
        SsoClient.Introspection result;
        try {
            result = sso.introspect(token);
        }
        catch (IOException e) {
            log.warn("SSO introspection failed: {}", e.toString());
            throw new ApiException(502, "SSO_UNAVAILABLE", "统一登录服务暂时连不上，请稍后再试");
        }
        if (!result.active()) {
            throw ApiException.unauthorized("BAD_TOKEN", "这个 token 无效或已过期，请到统一登录重新获取后再粘贴");
        }
        ConsoleUser user = users.of(result.account());
        if (!user.hasRole()) {
            log.warn("Console login refused for {}: neither a platform admin nor a tenant admin", result.account());
            throw ApiException.forbidden("NOT_ADMIN", notAdminMessage(result.account()));
        }
        Session session = sessions.start(result.account());
        log.info("Console login: {} ({})", session.account(), user.platformAdmin() ? "platform admin" : "admin of " + user.tenants());
        return Response.json(200, sessionJson(session, user, users.visibleTenants(user), reloadSeconds, dayOffset))
                .header("Set-Cookie", sessions.setCookieHeader(session));
    }

    private Object current(Request req)
    {
        Session session = sessions.verify(req.cookie(SessionService.COOKIE_NAME))
                .filter(s -> !revokedCheck.test(s))
                .orElseThrow(() -> ApiException.unauthorized("LOGIN_REQUIRED", "请先登录控制台"));
        ConsoleUser user = users.of(session.account());
        if (!user.hasRole()) {
            throw ApiException.forbidden("NOT_ADMIN", notAdminMessage(session.account()));
        }
        return sessionJson(session, user, users.visibleTenants(user), reloadSeconds, dayOffset);
    }

    private Object logout(Request req)
    {
        return Response.noContent().header("Set-Cookie", SessionService.clearCookieHeader());
    }

    private Object authConfig(Request req)
    {
        return oidc == null ? Map.of("oidcEnabled", false, "allowTokenLogin", true) : oidc.configPayload();
    }

    private Object oidcLogin(Request req)
    {
        if (oidc == null || !oidc.isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        String host = req.header("Host");
        String origin = "";
        if (host != null && !host.isBlank()) {
            String trimmedHost = host.trim();
            if (!trimmedHost.matches("^[A-Za-z0-9.-]+(:[0-9]{1,5})?$")) {
                throw ApiException.invalid("Host", "请求 Host 头格式无效");
            }
            origin = "https://" + trimmedHost;
        }
        ConsoleOidcService.LoginAttempt attempt = oidc.beginLoginAttempt(origin, req.query("next"));
        return Response.redirect(attempt.authorizeUrl())
                .header("Set-Cookie", attempt.setCookieHeader());
    }

    private Object oidcCallback(Request req)
    {
        enforceRateLimit(req.ip());
        if (oidc == null || !oidc.isEnabled()) {
            throw new ApiException(400, "OIDC_NOT_CONFIGURED", "尚未启用标准 OIDC 单点登录");
        }
        ConsoleOidcService.CallbackOutcome outcome = oidc.handleCallback(
                req.query("code"), req.query("state"), req.cookie(ConsoleOidcService.STATE_COOKIE_NAME));
        ConsoleUser user = users.of(outcome.account());
        if (!user.hasRole()) {
            log.warn("Console OIDC login refused for {}: neither a platform admin nor a tenant admin", outcome.account());
            throw ApiException.forbidden("NOT_ADMIN", notAdminMessage(outcome.account()));
        }
        Session session = sessions.start(outcome.account());
        log.info("Console OIDC login: {} ({})", session.account(), user.platformAdmin() ? "platform admin" : "admin of " + user.tenants());
        return Response.redirect(outcome.redirectAfter())
                .header("Set-Cookie", sessions.setCookieHeader(session))
                .header("Set-Cookie", ConsoleOidcService.clearStateCookieHeader());
    }

    void enforceRateLimit(String rawIp)
    {
        String ip = (rawIp == null || rawIp.isBlank()) ? "unknown" : rawIp.trim();
        long now = clock.millis();
        long cutoff = now - WINDOW_MS;
        if (attemptsByIp.size() >= maxTrackedIps && !attemptsByIp.containsKey(ip)) {
            attemptsByIp.entrySet().removeIf(entry -> {
                synchronized (entry.getValue()) {
                    while (!entry.getValue().isEmpty() && entry.getValue().peekFirst() <= cutoff) {
                        entry.getValue().pollFirst();
                    }
                    return entry.getValue().isEmpty();
                }
            });
            if (attemptsByIp.size() >= maxTrackedIps) {
                int toEvict = Math.max(1, maxTrackedIps / 10);
                // Snapshot immutable (ip, lastTs) pairs before sorting so concurrent mutations cannot violate TimSort's comparator contract.
                List<IpLastSeen> snapshot = new ArrayList<>(attemptsByIp.size());
                for (Map.Entry<String, Deque<Long>> entry : attemptsByIp.entrySet()) {
                    long lastTs;
                    synchronized (entry.getValue()) {
                        lastTs = entry.getValue().isEmpty() ? 0L : entry.getValue().peekLast();
                    }
                    snapshot.add(new IpLastSeen(entry.getKey(), lastTs));
                }
                snapshot.stream()
                        .sorted(Comparator.comparingLong(IpLastSeen::lastTs).thenComparing(IpLastSeen::ip))
                        .limit(toEvict)
                        .map(IpLastSeen::ip)
                        .forEach(attemptsByIp::remove);
            }
        }
        Deque<Long> window = attemptsByIp.computeIfAbsent(ip, _ -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= cutoff) {
                window.pollFirst();
            }
            if (window.size() >= maxLoginAttempts) {
                if (metrics != null) {
                    metrics.recordLoginRateLimited();
                }
                throw new ApiException(429, "LOGIN_RATE_LIMITED", "登录尝试过于频繁，请 1 分钟后再试");
            }
            window.addLast(now);
        }
    }

    static String notAdminMessage(String account)
    {
        return "账号 " + account + " 既不是平台管理员，也不是任何租户的管理员，不能登录控制台。"
                + "要管某个租户，请平台管理员在「租户」页把你加为它的管理员；要当平台管理员，请平台负责人把你加进 console 的 UQP_CONSOLE_ADMINS 配置";
    }

    /**
     * {@code {account, expiresAt, platformAdmin, tenants, reloadSeconds, dayOffset}}: tenants are the {@code {id, name}}
     * the caller may see (all for a platform admin); dayOffset is written like {@code +08:00}.
     */
    static Map<String, Object> sessionJson(Session session, ConsoleUser user, List<Map<String, Object>> tenants, int reloadSeconds, ZoneOffset dayOffset)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", session.account());
        m.put("expiresAt", session.expiresAt());
        m.put("platformAdmin", user.platformAdmin());
        m.put("tenants", tenants);
        m.put("reloadSeconds", reloadSeconds);
        m.put("dayOffset", ZoneOffset.UTC.equals(dayOffset) ? "+00:00" : dayOffset.getId());
        return m;
    }
}
