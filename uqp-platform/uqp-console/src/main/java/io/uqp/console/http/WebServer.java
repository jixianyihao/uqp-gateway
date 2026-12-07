package io.uqp.console.http;

import io.javalin.Javalin;
import io.javalin.community.ssl.SslPlugin;
import io.javalin.community.ssl.TlsConfig;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.http.HttpStatus;
import io.javalin.http.staticfiles.Location;
import io.javalin.json.JavalinJackson;
import io.uqp.console.ConsoleMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The console's web server on Javalin (Jetty 12.1): the route table, the access check after a route matched, the UI
 * from the classpath under {@code /ui/}, one error exit ({@code {"code","message","field"?}} for 4xx/5xx) and a log
 * line for every 4xx/5xx with its path and code.
 */
public final class WebServer
{
    private static final Logger log = LoggerFactory.getLogger(WebServer.class);
    /** Context attribute: the exception behind a 500, for the request log. */
    private static final String FAILURE = "uqp.failure";
    private static final String HSTS = "max-age=31536000; includeSubDomains";
    private static final String UI_CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self'; connect-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'";

    private WebServer() {}

    /**
     * @param accessCheck runs after a route matched and before its handler (the matched route's {@code Access} is
     * in {@code ctx.routeRoles()})
     * @param routes registers the routes
     * @param more further configuration, such as {@link #https}
     */
    public static Javalin create(Handler accessCheck, Consumer<Router> routes, Consumer<JavalinConfig> more)
    {
        return create(accessCheck, routes, more, null);
    }

    public static Javalin create(Handler accessCheck, Consumer<Router> routes, Consumer<JavalinConfig> more, ConsoleMetrics metrics)
    {
        return Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
            config.startup.showOldJavalinVersionWarning = false;
            config.jsonMapper(new JavalinJackson(Json.MAPPER, false));
            config.http.maxRequestSize = Request.MAX_BODY_BYTES;
            config.http.prefer405over404 = true;
            config.router.ignoreTrailingSlashes = false;
            config.concurrency.useVirtualThreads = true;
            // Stopping waits up to 2 s for requests in flight.
            config.jetty.modifyServer(server -> server.setStopTimeout(2_000));
            config.bundledPlugins.enableGlobalHeaders(headers -> headers.xContentTypeOptionsNoSniff());
            config.staticFiles.add(ui -> {
                ui.hostedPath = "/ui";
                ui.directory = "/ui";
                ui.location = Location.CLASSPATH;
                ui.roles = Set.of(Router.Access.PUBLIC);
                ui.headers = Map.of(
                        "Cache-Control", "no-cache",
                        "X-Frame-Options", "DENY",
                        "Strict-Transport-Security", HSTS,
                        "Referrer-Policy", "no-referrer",
                        "Content-Security-Policy", UI_CSP);
                ui.mimeTypes.add("text/html; charset=utf-8", "html");
                ui.mimeTypes.add("text/css; charset=utf-8", "css");
                ui.mimeTypes.add("text/javascript; charset=utf-8", "js", "mjs");
            });
            config.routes.beforeMatched(accessCheck);
            routes.accept(new Router(config.routes));
            config.routes.after(ctx -> {
                ctx.header("Strict-Transport-Security", HSTS);
                ctx.header("Referrer-Policy", "no-referrer");
                if (isApiV1(ctx.path())) {
                    ctx.header("Cache-Control", "no-store");
                }
            });
            config.routes.exception(ApiException.class, WebServer::fail);
            config.routes.exception(HttpResponseException.class, (e, ctx) -> fail(translate(e, ctx), ctx));
            config.routes.exception(Exception.class, (e, ctx) -> {
                ctx.attribute(FAILURE, e);
                fail(new ApiException(500, "INTERNAL_ERROR", "控制台内部出错，请稍后重试；如果一直出现，请把时间点告诉平台负责人查看 console 日志"), ctx);
            });
            config.requestLogger.http((ctx, _) -> logOutcome(ctx, metrics));
            more.accept(config);
        });
    }

    /**
     * HTTPS only, on {@code port}, from the PEM files of Secret {@code uqp-console-tls}: {@code tls.crt} (the leaf
     * certificate, optionally followed by its chain) and {@code tls.key} (PKCS#8, PKCS#1 or SEC1 EC, unencrypted).
     * TLS 1.3, or 1.2 for older clients; no plain-HTTP listener.
     */
    public static Consumer<JavalinConfig> https(Path certFile, Path keyFile, int port)
            throws IOException
    {
        // Fails fast without the certificate, with a hint where it comes from.
        if (!Files.isRegularFile(certFile) || !Files.isRegularFile(keyFile)) {
            throw new IOException("HTTPS certificate or key not found: " + certFile + ", " + keyFile + " (mount Secret uqp-console-tls)");
        }
        return config -> config.registerPlugin(new SslPlugin(ssl -> {
            try {
                ssl.pemFromPath(certFile.toString(), keyFile.toString());
            }
            catch (RuntimeException e) {
                throw new IllegalStateException("Cannot use the HTTPS certificate or key " + certFile + ", " + keyFile
                        + " (Secret uqp-console-tls): " + e.getMessage(), e);
            }
            ssl.insecure = false;
            ssl.securePort = port;
            // Mozilla "intermediate": the preset lists no TLS 1.3 suites, so add the "modern" ones.
            ssl.tlsConfig = new TlsConfig(
                    Stream.concat(Arrays.stream(TlsConfig.MODERN.getCipherSuites()), Arrays.stream(TlsConfig.INTERMEDIATE.getCipherSuites())).toArray(String[]::new),
                    new String[] {"TLSv1.3", "TLSv1.2"});
            // Clients use several names (service DNS, a port-forward to localhost); the Host header is not checked.
            ssl.sniHostCheck = false;
        }));
    }

    private static void fail(ApiException e, Context ctx)
    {
        Router.write(ctx, e.toResponse());
        if (isApiV1(ctx.path())) {
            ctx.header("Cache-Control", "no-store");
        }
    }

    private static boolean isApiV1(String path)
    {
        return path != null && (path.startsWith("/api/v1/") || "/api/v1".equals(path));
    }

    /** Javalin's own refusals (no route, wrong method, body too large) in the console's error format. */
    private static ApiException translate(HttpResponseException e, Context ctx)
    {
        return switch (e.getStatus()) {
            case 404 -> ApiException.notFound(ctx.path().startsWith("/ui/") ? "没有这个页面文件" : "没有这个地址：" + ctx.path());
            case 405 -> new ApiException(405, "METHOD_NOT_ALLOWED", "这个地址不支持 " + ctx.method() + " 请求", null,
                    Map.of("allowed", Arrays.stream(e.getDetails().getOrDefault("availableMethods", "").split(","))
                            .map(String::trim)
                            .filter(m -> !m.isEmpty())
                            .toList()));
            case 413 -> new ApiException(413, "BODY_TOO_LARGE", "请求内容太大，最多 1 MiB");
            default -> new ApiException(e.getStatus(), HttpStatus.forStatus(e.getStatus()).name(), "请求没有被受理（HTTP " + e.getStatus() + "）");
        };
    }

    private static void logOutcome(Context ctx, ConsoleMetrics metrics)
    {
        int status = ctx.statusCode();
        if (metrics != null) {
            metrics.recordHttp(status);
        }
        if (status < 400) {
            return;
        }
        String code = ctx.attribute(Router.ERROR_CODE);
        String operator = Request.operatorOf(ctx);
        Object[] args = {ctx.method(), ctx.path(), status, code == null ? "-" : code, operator == null ? "-" : operator, ctx.attribute(FAILURE)};
        if (status >= 500) {
            log.error("{} {} -> {} {} (operator {})", args);
        }
        else {
            log.warn("{} {} -> {} {} (operator {})", args);
        }
    }
}
