package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;

/**
 * Shared Javalin HTTP request helpers for bounded-context route controllers.
 */
public final class RouteSupport
{
    private RouteSupport() {}

    public static AuthenticatedUser requireUser(WorkspaceAuth auth, Context ctx)
    {
        return auth.authenticateCookie(ctx.cookie(WorkspaceAuth.COOKIE_NAME));
    }

    public static JsonNode parseBody(Context ctx)
    {
        String raw = ctx.body();
        if (raw == null || raw.isBlank()) {
            return WorkspaceJson.MAPPER.createObjectNode();
        }
        JsonNode node = WorkspaceJson.tryParse(raw);
        if (node == null || !node.isObject()) {
            throw WorkspaceApiException.badRequest("INVALID_JSON", "请求体必须是合法的 JSON 对象");
        }
        return node;
    }

    public static int intParam(Context ctx, String name, int fallback)
    {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(v.trim());
        }
        catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static String clientIp(Context ctx)
    {
        String xri = ctx.header("X-Real-IP");
        return (xri != null && !xri.isBlank()) ? xri.trim() : ctx.ip();
    }

    public static boolean isTenantAdmin(AuthenticatedUser user)
    {
        return user.identity().platformAdmin() || user.identity().adminTenants().contains(user.tenant());
    }
}
