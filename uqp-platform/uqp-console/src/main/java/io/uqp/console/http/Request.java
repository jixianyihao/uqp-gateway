package io.uqp.console.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.uqp.console.auth.ConsoleUser;

/**
 * One incoming request as a handler sees it: path parameters, query, body and the operator. A thin view of Javalin's
 * {@link Context}.
 */
public final class Request
{
    /** Every management and internal request is small JSON; Javalin answers 413 above this. */
    public static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final String OPERATOR = "uqp.operator";
    private static final String USER = "uqp.user";

    private final Context ctx;
    private JsonNode json;

    Request(Context ctx)
    {
        this.ctx = ctx;
    }

    /** Records who is calling, for the handler and the request log (set by the access check). */
    public static void identify(Context ctx, String operator, ConsoleUser user)
    {
        ctx.attribute(OPERATOR, operator);
        if (user != null) {
            ctx.attribute(USER, user);
        }
    }

    static String operatorOf(Context ctx)
    {
        return ctx.attribute(OPERATOR);
    }

    /** A path parameter, decoded; null when the route has none of that name. */
    public String path(String name)
    {
        return ctx.pathParamMap().get(name);
    }

    /** A query parameter, trimmed; null when absent or blank. */
    public String query(String name)
    {
        String value = ctx.queryParam(name);
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** The query string as sent (still encoded), or null. */
    public String rawQuery()
    {
        return ctx.queryString();
    }

    public String header(String name)
    {
        return ctx.header(name);
    }

    public String cookie(String name)
    {
        return ctx.cookie(name);
    }

    /** Caller IP as seen by Jetty. */
    public String ip()
    {
        return ctx.ip();
    }

    /** Who is acting: the console account of the session, or {@code internal-serving} / {@code internal-adapter}. */
    public String operator()
    {
        return operatorOf(ctx);
    }

    /** The console user of a session route (platform or tenant admin, roles read on this request); null elsewhere. */
    public ConsoleUser user()
    {
        return ctx.attribute(USER);
    }

    /** The body as text; more than {@link #MAX_BODY_BYTES} is refused with 413. */
    public String body()
    {
        return ctx.body();
    }

    /** The body as a JSON object; an empty body is an empty object. */
    public JsonNode json()
    {
        if (json == null) {
            String text = body();
            if (text.isBlank()) {
                json = Json.MAPPER.createObjectNode();
                return json;
            }
            JsonNode parsed;
            try {
                parsed = Json.MAPPER.readTree(text);
            }
            catch (JsonProcessingException e) {
                throw ApiException.badRequest("请求内容不是有效的 JSON，请检查后重试");
            }
            if (parsed == null || !parsed.isObject()) {
                throw ApiException.badRequest("请求内容应是一个 JSON 对象");
            }
            json = parsed;
        }
        return json;
    }
}
