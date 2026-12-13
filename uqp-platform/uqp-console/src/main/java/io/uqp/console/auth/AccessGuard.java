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
        switch (access) {
            case PUBLIC -> {}
            case SERVING_TOKEN -> internal(ctx, Caller.SERVING);
            case ADAPTER_TOKEN -> internal(ctx, Caller.ADAPTER);
            case WORKSPACE_TOKEN -> internal(ctx, Caller.WORKSPACE);
            case ADMIN, PLATFORM_ADMIN -> session(ctx, access);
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
