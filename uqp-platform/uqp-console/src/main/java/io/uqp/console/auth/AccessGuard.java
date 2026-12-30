package io.uqp.console.auth;

import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;
import io.uqp.console.auth.InternalTokens.Caller;
import io.uqp.console.auth.SessionService.Session;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router.Access;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Decides who is calling and whether he may call the matched route: a console user through the session cookie
 * ({@code /api/**} only), with his roles read now and person revocation verified, or a platform service through its
 * own internal token ({@code /internal/**} only, each token on its own paths). Runs after a route matched, before its
 * handler.
 */
public final class AccessGuard
{
    private final SessionService sessions;
    private final InternalTokens tokens;
    private final Function<String, ConsoleUser> users;
    private final Predicate<Session> revokedCheck;

    /**
     * @param users the roles of a signed-in account, read on every request (platform admin list, uqp_tenant_admin)
     */
    public AccessGuard(SessionService sessions, InternalTokens tokens, Function<String, ConsoleUser> users)
    {
        this(sessions, tokens, users, _ -> false);
    }

    public AccessGuard(SessionService sessions, InternalTokens tokens, Function<String, ConsoleUser> users, Predicate<Session> revokedCheck)
    {
        this.sessions = sessions;
        this.tokens = tokens;
        this.users = users;
        this.revokedCheck = revokedCheck == null ? _ -> false : revokedCheck;
    }

    /**
     * The signed-in console user of a session cookie with the roles he holds now, or empty when the cookie is missing,
     * not valid, or revoked. A user without any role (no longer an admin) is returned too, so the answer can say so.
     */
    public Optional<ConsoleUser> user(String sessionCookie)
    {
        return sessions.verify(sessionCookie)
                .filter(s -> !revokedCheck.test(s))
                .map(s -> users.apply(s.account()));
    }

    /** The platform services whose internal token is this {@code Authorization} header (empty when none matches). */
    public Set<Caller> internalCallers(String authorization)
    {
        return tokens.callersOf(authorization);
    }

    /** Checks the matched route's {@link Access} and records the operator, or throws the refusal. */
    public void check(Context ctx)
    {
        // Every route and the UI carry an Access; only a request that will answer 404 has none.
        Access access = ctx.routeRoles().stream()
                .filter(Access.class::isInstance)
                .map(Access.class::cast)
                .findFirst()
                .orElseThrow(NotFoundResponse::new);
        verifyCsrfIfMutatingApi(ctx);
        switch (access) {
            case PUBLIC -> {}
            case SERVING_TOKEN -> internal(ctx, Caller.SERVING);
            case ADAPTER_TOKEN -> internal(ctx, Caller.ADAPTER);
            case WORKSPACE_TOKEN -> internal(ctx, Caller.WORKSPACE);
            case ADMIN, PLATFORM_ADMIN -> session(ctx, access);
        }
    }

    private static void verifyCsrfIfMutatingApi(Context ctx)
    {
        String path = ctx.path();
        if (path == null || !path.startsWith("/api/")) {
            return;
        }
        String method = ctx.method().name();
        if (!"POST".equals(method) && !"PUT".equals(method) && !"PATCH".equals(method) && !"DELETE".equals(method)) {
            return;
        }
        String secFetchSite = ctx.header("Sec-Fetch-Site");
        if (secFetchSite != null && !secFetchSite.isBlank()) {
            String site = secFetchSite.trim().toLowerCase(java.util.Locale.ROOT);
            if (!"same-origin".equals(site) && !"none".equals(site)) {
                throw ApiException.forbidden("CSRF_REJECTED", "跨站请求被拒绝（Sec-Fetch-Site=" + site + "）");
            }
        }
        String origin = ctx.header("Origin");
        String referer = ctx.header("Referer");
        boolean browserContext = (origin != null && !origin.isBlank())
                || (referer != null && !referer.isBlank())
                || (secFetchSite != null && !secFetchSite.isBlank());
        if (browserContext) {
            String contentType = ctx.header("Content-Type");
            if (contentType != null) {
                String base = contentType.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
                if ("text/plain".equals(base) || "application/x-www-form-urlencoded".equals(base) || "multipart/form-data".equals(base)) {
                    throw ApiException.forbidden("CSRF_REJECTED", "非法请求 Content-Type，拒绝跨站表单提交");
                }
            }
        }
        if (origin != null && !origin.isBlank()) {
            verifySameHost(ctx, origin.trim(), "Origin");
        }
        else if (referer != null && !referer.isBlank()) {
            verifySameHost(ctx, referer.trim(), "Referer");
        }
    }

    private static void verifySameHost(Context ctx, String headerValue, String headerName)
    {
        String host = ctx.header("Host");
        if (host == null || host.isBlank()) {
            throw ApiException.forbidden("CSRF_REJECTED", "跨站请求校验失败：缺少 Host 头");
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(headerValue);
        }
        catch (IllegalArgumentException e) {
            throw ApiException.forbidden("CSRF_REJECTED", "跨站请求 " + headerName + " 格式无效");
        }
        String uriHost = uri.getHost();
        if (uriHost == null || uriHost.isBlank()) {
            throw ApiException.forbidden("CSRF_REJECTED", "跨站请求 " + headerName + " 缺少主机名");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if ("https".equalsIgnoreCase(ctx.scheme()) && !"https".equals(scheme)) {
            throw ApiException.forbidden("CSRF_REJECTED", "跨站请求协议不匹配");
        }
        int port = uri.getPort();
        String sourceHostPort = (port <= 0 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80))
                ? uriHost.toLowerCase(java.util.Locale.ROOT)
                : uriHost.toLowerCase(java.util.Locale.ROOT) + ":" + port;
        String expectedHostPort = host.trim().toLowerCase(java.util.Locale.ROOT);
        if (expectedHostPort.endsWith(":443") && "https".equals(scheme)) {
            expectedHostPort = expectedHostPort.substring(0, expectedHostPort.length() - 4);
        }
        else if (expectedHostPort.endsWith(":80") && "http".equals(scheme)) {
            expectedHostPort = expectedHostPort.substring(0, expectedHostPort.length() - 3);
        }
        if (!sourceHostPort.equals(expectedHostPort)) {
            throw ApiException.forbidden("CSRF_REJECTED", "跨站请求 " + headerName + " 与服务域名不匹配");
        }
    }

    private void session(Context ctx, Access access)
    {
        ConsoleUser user = user(ctx.cookie(SessionService.COOKIE_NAME))
                .orElseThrow(() -> ApiException.unauthorized("LOGIN_REQUIRED", "请先登录控制台"));
        if (!user.hasRole()) {
            throw ApiException.forbidden("NOT_ADMIN", "账号 " + user.account() + " 现在既不是平台管理员，也不是任何租户的管理员，不能再使用控制台");
        }
        if (access == Access.PLATFORM_ADMIN && !user.platformAdmin()) {
            throw ApiException.forbidden("PLATFORM_ADMIN_ONLY", "这个功能只有平台管理员能用；租户管理员只管自己租户的资源组、分组规则、临时提额、用量和服务账号");
        }
        Request.identify(ctx, user.account(), user);
    }

    /** Each internal token opens only its own paths; the serving gateway and the adapters only look at the status. */
    private void internal(Context ctx, Caller required)
    {
        Set<Caller> callers = internalCallers(ctx.header("Authorization"));
        if (!callers.contains(required)) {
            if (!callers.isEmpty()) {
                throw ApiException.forbidden("WRONG_TOKEN_SCOPE", "这个内部凭据不能访问这个地址");
            }
            throw ApiException.unauthorized("UNAUTHORIZED", "内部凭据无效");
        }
        Request.identify(ctx, "internal-" + required.file(), null);
    }
}
