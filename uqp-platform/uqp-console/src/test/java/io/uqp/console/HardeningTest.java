package io.uqp.console;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.api.SessionHandler;
import io.uqp.console.api.SystemHealthHandler;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.Json;
import io.uqp.console.http.Router;
import io.uqp.console.http.SafeOutboundHttp;
import io.uqp.console.http.WebServer;
import io.uqp.console.tenant.TrinoInfoClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HardeningTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path tempDir;

    @Test
    void metricsAndSecurityHeadersWorkWithoutDatabase()
    {
        ConsoleMetrics metrics = new ConsoleMetrics();
        SessionService sessions = new SessionService(() -> new byte[32], Set.of(), Clock.systemUTC());
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, Clock.systemUTC()), a -> new ConsoleUser(a, false, Set.of()));
        Javalin app = WebServer.create(guard::check, router -> router
                .get("/healthz", Router.Access.PUBLIC, _ -> Map.of("status", "ok"))
                .get("/metrics", Router.Access.PUBLIC, _ -> io.uqp.console.http.Response.text(200, ConsoleMetrics.CONTENT_TYPE, metrics.renderPrometheus(null))),
                _ -> {},
                metrics);
        JavalinTest.test(app, (_, client) -> {
            HttpResponse<String> ui = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/ui/")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ui.statusCode());
            assertTrue(ui.headers().firstValue("Strict-Transport-Security").orElse("").contains("max-age=31536000"));
            assertTrue(ui.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
            assertEquals("no-referrer", ui.headers().firstValue("Referrer-Policy").orElse(""));

            HttpResponse<String> hz = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/healthz")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, hz.statusCode());
            assertTrue(hz.headers().firstValue("Strict-Transport-Security").orElse("").contains("max-age=31536000"));

            HttpResponse<String> m = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/metrics")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, m.statusCode());
            assertTrue(m.body().contains("uqp_console_db_ready 0"));
            assertTrue(m.body().contains("uqp_console_http_requests_total{status_class=\"2xx\"}"));
        });
    }

    @Test
    void loginRateLimiterRejectsExcessiveAttemptsAndIncrementsMetric()
            throws Exception
    {
        HttpServer ssoServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ssoServer.createContext("/introspect", exchange -> {
            byte[] bytes = "{\"active\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        ssoServer.start();
        try {
            ConsoleMetrics metrics = new ConsoleMetrics();
            Clock fixed = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC);
            SessionService sessions = new SessionService(() -> new byte[32], Set.of("vip_admin"), fixed);
            AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, fixed), a -> new ConsoleUser(a, "vip_admin".equals(a), Set.of()));
            SsoClient sso = new SsoClient("http://127.0.0.1:" + ssoServer.getAddress().getPort() + "/introspect", "uqp-gateway", CLIENT);
            Javalin app = WebServer.create(guard::check, router -> new SessionHandler(
                    sessions, new ConsoleUsers(null, _ -> true), sso, 30, ZoneOffset.ofHours(8), metrics, fixed, 2).register(router), _ -> {}, metrics);
            JavalinTest.test(app, (_, client) -> {
                for (int i = 0; i < 2; i++) {
                    HttpResponse<String> bad = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"t\"}"))
                            .build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(401, bad.statusCode());
                }
                HttpResponse<String> limited = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"t\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(429, limited.statusCode());
                assertEquals("LOGIN_RATE_LIMITED", Json.tryParse(limited.body()).path("code").asText());
                assertEquals(1L, metrics.loginRateLimitedCount());
            });
        }
        finally {
            ssoServer.stop(0);
        }
    }

    @Test
    void systemHealthHandlerProbesGatewayReadyz()
            throws Exception
    {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        Path signDir = tempDir.resolve("sign-keys");
        java.nio.file.Files.createDirectories(signDir);
        java.nio.file.Files.writeString(signDir.resolve("k1.key"),
                "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(kp.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");

        HttpServer gw = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gw.createContext("/uqp/readyz", exchange -> {
            byte[] bytes = "{\"ready\":true,\"keysReady\":true,\"configReady\":true,\"configAgeSeconds\":3}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        gw.start();
        try {
            SessionService sessions = new SessionService(() -> new byte[32], Set.of("vip_admin"), Clock.systemUTC());
            AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, Clock.systemUTC()), a -> new ConsoleUser(a, true, Set.of()));
            ServiceTokenService tokens = new ServiceTokenService(signDir, "k1");
            GatewayClient gwClient = new GatewayClient("http://127.0.0.1:" + gw.getAddress().getPort(), CLIENT, tokens);
            String cookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("vip_admin"));
            Javalin app = WebServer.create(guard::check,
                    router -> new SystemHealthHandler(null, gwClient, 10, ZoneOffset.ofHours(8)).register(router),
                    _ -> {});
            JavalinTest.test(app, (_, client) -> {
                HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/system/health"))
                        .header("Cookie", cookie)
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, r.statusCode());
                var body = Json.tryParse(r.body());
                assertEquals("DEGRADED", body.path("status").asText());
                assertEquals("DOWN", body.path("postgres").path("status").asText());
                assertEquals("UP", body.path("gateway").path("status").asText());
                assertEquals(3L, body.path("gateway").path("configAgeSeconds").asLong());
                assertTrue(body.path("zeroK8sRbac").asBoolean());
            });
        }
        finally {
            gw.stop(0);
        }
    }

    @Test
    void personRevocationInvalidatesSessionAndLogoutClearsCookie()
            throws Exception
    {
        AtomicBoolean personRevoked = new AtomicBoolean(false);
        Clock fixed = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC);
        SessionService sessions = new SessionService(() -> new byte[32], Set.of("vip_admin"), fixed);
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, fixed),
                a -> new ConsoleUser(a, "vip_admin".equals(a), Set.of()),
                _ -> personRevoked.get());
        SessionHandler sessionHandler = new SessionHandler(
                sessions, new ConsoleUsers(null, _ -> true), new SsoClient("", "uqp-gateway", CLIENT),
                30, ZoneOffset.ofHours(8), null, fixed, 20,
                _ -> personRevoked.get());
        Javalin app = WebServer.create(guard::check, router -> {
            sessionHandler.register(router);
            router.get("/api/v1/protected", Router.Access.ADMIN, req -> Map.of("ok", req.operator()));
        }, _ -> {});

        SessionService.Session session = sessions.start("vip_admin");
        String cookie = SessionService.COOKIE_NAME + "=" + sessions.encode(session);
        JavalinTest.test(app, (_, client) -> {
            // Valid before revocation.
            assertEquals(200, CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/protected"))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());

            // Logout clears the session cookie cleanly.
            HttpResponse<String> logout = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                    .header("Cookie", cookie)
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, logout.statusCode());
            assertTrue(logout.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0"));

            // Emergency person revocation invalidates the session immediately on guarded routes and GET /api/v1/session.
            personRevoked.set(true);
            HttpResponse<String> afterProtected = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/protected"))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, afterProtected.statusCode());
            assertEquals("LOGIN_REQUIRED", Json.tryParse(afterProtected.body()).path("code").asText());

            HttpResponse<String> afterCurrent = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, afterCurrent.statusCode());
            assertEquals("LOGIN_REQUIRED", Json.tryParse(afterCurrent.body()).path("code").asText());
        });
    }

    @Test
    void postgresHikariConfigSetsSocketConnectAndStatementTimeouts()
    {
        HikariConfig pg = ConsoleApp.hikariConfig("pg-pool", "jdbc:postgresql://pg:5432/uqp_gateway", "u", "p", 10, true);
        assertEquals("5", pg.getDataSourceProperties().getProperty("connectTimeout"));
        assertEquals("15", pg.getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("-c statement_timeout=15000", pg.getDataSourceProperties().getProperty("options"));

        HikariConfig other = ConsoleApp.hikariConfig("h2-pool", "jdbc:h2:mem:test", "u", "p", 2, false);
        assertNull(other.getDataSourceProperties().getProperty("connectTimeout"));
        assertNull(other.getDataSourceProperties().getProperty("socketTimeout"));
        assertNull(other.getDataSourceProperties().getProperty("options"));
    }

    @Test
    void safeOutboundHttpBlocksCloudMetadataAndOversizedResponsesWhileAllowingIntranetAndLoopback()
            throws Exception
    {
        for (String metadataTarget : List.of(
                "169.254.169.254",
                "169.254.170.2",
                "::ffff:169.254.169.254",
                "fd00:ec2::254",
                "metadata.google.internal",
                "metadata.goog",
                "instance-data.ec2.internal")) {
            assertThrows(IllegalArgumentException.class, () -> SafeOutboundHttp.validateOutboundTarget(metadataTarget), metadataTarget);
        }
        // Intranet, private, loopback, and Kubernetes service targets are allowed for internal enterprise deployments.
        for (String allowed : List.of("127.0.0.1", "::1", "localhost", "10.96.0.1", "10.0.1.5", "172.16.0.10", "192.168.1.20")) {
            SafeOutboundHttp.validateOutboundTarget(allowed);
        }

        // Bounded response body rejects both oversized Content-Length and oversized chunked responses.
        HttpServer srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        srv.createContext("/fixed", ex -> {
            byte[] payload = "a".repeat(2048).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        srv.createContext("/chunked", ex -> {
            ex.sendResponseHeaders(200, 0); // chunked transfer encoding
            byte[] chunk = "b".repeat(512).getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 6; i++) {
                ex.getResponseBody().write(chunk);
                ex.getResponseBody().flush();
            }
            ex.close();
        });
        srv.createContext("/ok", ex -> {
            byte[] payload = "{\"environment\":\"prod_trino\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        srv.createContext("/v1/info", ex -> {
            byte[] payload = ("{\"environment\":\"" + "x".repeat(80 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            assertThrows(IOException.class, () -> CLIENT.send(
                    HttpRequest.newBuilder(URI.create(base + "/fixed")).GET().build(),
                    SafeOutboundHttp.boundedString(1024)));
            assertThrows(IOException.class, () -> CLIENT.send(
                    HttpRequest.newBuilder(URI.create(base + "/chunked")).GET().build(),
                    SafeOutboundHttp.boundedString(1024)));
            HttpResponse<String> ok = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(base + "/ok")).GET().build(),
                    SafeOutboundHttp.boundedString(1024));
            assertEquals(200, ok.statusCode());
            assertTrue(ok.body().contains("prod_trino"));

            // TrinoInfoClient blocks cloud metadata and rejects >64KB /v1/info responses.
            TrinoInfoClient infoClient = new TrinoInfoClient(CLIENT);
            assertThrows(IllegalArgumentException.class, () -> infoClient.environment("http://169.254.169.254"));
            assertThrows(IOException.class, () -> infoClient.environment(base));
        }
        finally {
            srv.stop(0);
        }
    }
}
