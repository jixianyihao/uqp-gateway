package io.uqp.workspace.proxy;

import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * Same-origin reverse proxy forwarding {@code /api/v1/**} to {@code uqp-console}.
 * Preserves {@code uqp-console}'s strict {@code AccessGuard} (non-admins still receive {@code 403 NOT_ADMIN}),
 * forwards only the Console session cookie and never proxies {@code /internal/**}.
 */
public final class ConsoleApiProxy
{
    public static final String COOKIE_NAME = "uqp_console_session";
    private static final Logger log = LoggerFactory.getLogger(ConsoleApiProxy.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Set<String> PASS_RESPONSE_HEADERS = Set.of(
            "content-type", "set-cookie", "etag", "cache-control", "retry-after");

    private final String consoleBaseUrl;
    private final HttpClient http;

    public ConsoleApiProxy(String consoleBaseUrl, HttpClient http)
    {
        this.consoleBaseUrl = consoleBaseUrl.replaceAll("/+$", "");
        this.http = http;
    }

    public void forward(Context ctx)
    {
        String path = ctx.path();
        if (!path.startsWith("/api/v1/") && !"/api/v1".equals(path)) {
            ctx.status(403).json(java.util.Map.of("code", "FORBIDDEN", "message", "仅允许代理控制台 /api/v1 接口"));
            return;
        }
        String qs = ctx.queryString();
        String target = consoleBaseUrl + path + (qs != null && !qs.isEmpty() ? "?" + qs : "");
        String method = ctx.method().name();

        byte[] reqBody = ctx.bodyAsBytes();
        HttpRequest.BodyPublisher publisher = (reqBody != null && reqBody.length > 0 && !method.equals("GET") && !method.equals("HEAD"))
                ? HttpRequest.BodyPublishers.ofByteArray(reqBody)
                : HttpRequest.BodyPublishers.noBody();

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target))
                .timeout(TIMEOUT)
                .method(method, publisher);

        String session = ctx.cookie(COOKIE_NAME);
        if (session != null && session.matches("[a-zA-Z0-9._-]+")) {
            builder.header("Cookie", COOKIE_NAME + "=" + session);
        }
        copyHeader(ctx, builder, "Content-Type");
        copyHeader(ctx, builder, "Accept");
        copyHeader(ctx, builder, "If-None-Match");
        String clientIp = ctx.header("X-Real-IP");
        if (clientIp == null || clientIp.isBlank()) {
            clientIp = ctx.ip();
        }
        if (clientIp != null && !clientIp.isBlank()) {
            builder.header("X-Real-IP", clientIp);
        }

        try {
            HttpResponse<byte[]> resp = http.send(builder.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofByteArray(), 16L * 1024 * 1024));
            ctx.status(resp.statusCode());
            resp.headers().map().forEach((name, values) -> {
                if (PASS_RESPONSE_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                    for (String v : values) {
                        if ("set-cookie".equalsIgnoreCase(name) && !v.startsWith(COOKIE_NAME + "=")) {
                            continue;
                        }
                        ctx.res().addHeader(name, v);
                    }
                }
            });
            byte[] body = resp.body();
            if (body != null && body.length > 0 && resp.statusCode() != 204 && resp.statusCode() != 304) {
                ctx.result(body);
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ctx.status(502).json(java.util.Map.of("code", "CONSOLE_INTERRUPTED", "message", "转发控制台请求被中断"));
        }
        catch (IOException e) {
            log.warn("Proxy {} {} to uqp-console failed: {}", method, path, e.toString());
            ctx.status(502).json(java.util.Map.of("code", "CONSOLE_UNAVAILABLE", "message", "治理控制面暂不可达，请稍后重试"));
        }
    }

    private static void copyHeader(Context ctx, HttpRequest.Builder builder, String name)
    {
        List<String> values = ctx.req().getHeaders(name) != null
                ? java.util.Collections.list(ctx.req().getHeaders(name))
                : List.of();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                builder.header(name, v);
            }
        }
    }
}
