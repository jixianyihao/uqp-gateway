package io.uqp.console.http;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.javalin.security.RouteRole;

/**
 * The console's route table on Javalin: {@code METHOD /path/{param}}, who may call it and the handler. Handlers take a
 * {@link Request} and return a {@link Response}, or any other object to send as a 200 JSON body.
 */
public final class Router
{
    /** Who may call a route; checked by {@code AccessGuard} after the route matched, before its handler runs. */
    public enum Access
            implements RouteRole
    {
        /** Anyone (static files, health, login). */
        PUBLIC,
        /**
         * A console session (the login cookie) of a platform admin or of a tenant admin; the handler limits a tenant
         * admin to his tenants. Internal tokens are not accepted here.
         */
        ADMIN,
        /** A console session of a platform admin only. */
        PLATFORM_ADMIN,
        /** Only the serving gateway's internal token. */
        SERVING_TOKEN,
        /** Only the db-adapters' internal token. */
        ADAPTER_TOKEN,
        /** Only the workspace service's internal token. */
        WORKSPACE_TOKEN
    }

    @FunctionalInterface
    public interface Handler
    {
        /** Returns a {@link Response}, or any other object to send as a 200 JSON body. */
        Object handle(Request request)
                throws Exception;
    }

    /** Context attribute: the error code of a 4xx/5xx answer, for the request log. */
    static final String ERROR_CODE = "uqp.errorCode";

    private final JavalinDefaultRoutingApi routes;

    public Router(JavalinDefaultRoutingApi routes)
    {
        this.routes = routes;
    }

    public Router get(String path, Access access, Handler handler)
    {
        return add(HandlerType.GET, path, access, handler);
    }

    public Router post(String path, Access access, Handler handler)
    {
        return add(HandlerType.POST, path, access, handler);
    }

    public Router put(String path, Access access, Handler handler)
    {
        return add(HandlerType.PUT, path, access, handler);
    }

    public Router delete(String path, Access access, Handler handler)
    {
        return add(HandlerType.DELETE, path, access, handler);
    }

    private Router add(HandlerType method, String path, Access access, Handler handler)
    {
        routes.addHttpHandler(method, path, ctx -> {
            Object result = handler.handle(new Request(ctx));
            write(ctx, result instanceof Response r ? r : Response.json(200, result));
        }, access);
        return this;
    }

    /** Sends a response: status, headers, content type and body (none for 204 and 304). */
    static void write(Context ctx, Response response)
    {
        ctx.status(response.status());
        response.headers().forEach((name, values) -> values.forEach(v -> ctx.res().addHeader(name, v)));
        if (response.contentType() != null) {
            ctx.contentType(response.contentType());
        }
        byte[] body = response.body();
        if (body != null && body.length > 0 && response.status() != 204 && response.status() != 304) {
            ctx.result(body);
        }
        if (response.errorCode() != null) {
            ctx.attribute(ERROR_CODE, response.errorCode());
        }
    }
}
