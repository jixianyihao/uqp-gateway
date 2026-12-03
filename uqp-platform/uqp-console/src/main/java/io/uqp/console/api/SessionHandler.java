package io.uqp.console.api;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private final SessionService sessions;
    private final ConsoleUsers users;
    private final SsoClient sso;
    private final int reloadSeconds;
    private final ZoneOffset dayOffset;

    public SessionHandler(SessionService sessions, ConsoleUsers users, SsoClient sso, int reloadSeconds, ZoneOffset dayOffset)
    {
        this.sessions = sessions;
        this.users = users;
        this.sso = sso;
        this.reloadSeconds = reloadSeconds;
        this.dayOffset = dayOffset;
    }

    public void register(Router router)
    {
        router.post("/api/v1/session", PUBLIC, this::login)
                .get("/api/v1/session", PUBLIC, this::current)
                .delete("/api/v1/session", PUBLIC, _ -> Response.noContent().header("Set-Cookie", SessionService.clearCookieHeader()));
    }

    private record LoginInput(
            @NotBlank(message = "token不能为空")
            @Size(max = 8192, message = "token最多 8192 个字符")
            String token) {}

    private Object login(Request req)
            throws IOException
    {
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
                .orElseThrow(() -> ApiException.unauthorized("LOGIN_REQUIRED", "请先登录控制台"));
        ConsoleUser user = users.of(session.account());
        if (!user.hasRole()) {
            throw ApiException.forbidden("NOT_ADMIN", notAdminMessage(session.account()));
        }
        return sessionJson(session, user, users.visibleTenants(user), reloadSeconds, dayOffset);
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
