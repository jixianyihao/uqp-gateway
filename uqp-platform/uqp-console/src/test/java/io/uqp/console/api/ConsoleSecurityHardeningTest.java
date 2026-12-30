package io.uqp.console.api;

import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.ServiceTokenService;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.ConsoleUsers;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.WebServer;
import io.uqp.console.tenant.Tenants.Tenant;
import io.uqp.console.tenant.TrinoBackstop;
import io.uqp.console.tenant.TrinoBackstop.Cluster;
import io.uqp.console.tenant.TrinoBackstopWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Targeted security and stability tests for P0-8/P1-15/P1-16/P2 handler hardening:
 * SSRF &amp; bounded HTTP responses, dry-run case-insensitive headers &amp; concurrency cap,
 * Trino backstop sync cache + Semaphore(2), Overview error-skipping cache, and SessionHandler rate-limit eviction.
 */
class ConsoleSecurityHardeningTest
{
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path tempDir;

    @Test
    void trinoRoutingHardeningChecksCaseInsensitiveHeadersTimeoutAdminOnlyBoundedBodyAndConcurrencyCap()
            throws Exception
    {
        // Case-insensitive externalHeaders check (static helper + live HTTP).
        assertTrue(TrinoRoutingHandler.hasReservedClientTagHeader(Json.tryParse("{\"x-trino-client-tags\":\"uqp.vip=P0\"}")));
        assertTrue(TrinoRoutingHandler.hasReservedClientTagHeader(Json.tryParse("{\"X-TRINO-CLIENT-TAGS\":\"foo, UQP.wl=SERVING\"}")));
        assertTrue(TrinoRoutingHandler.hasReservedClientTagHeader(Json.tryParse("{\"x-Trino-Client-Tags\":[\"uqp.tenant=bi\"]}")));
        assertFalse(TrinoRoutingHandler.hasReservedClientTagHeader(Json.tryParse("{\"x-trino-client-tags\":\"team=bi\"}")));

        // Cloud metadata endpoints are blocked; internal/private/loopback endpoints are permitted.
        TrinoRoutingHandler handler = new TrinoRoutingHandler(null, new AuditLog(), null, CLIENT, ZoneOffset.UTC, Clock.systemUTC());
        for (String badUrl : List.of("http://169.254.169.254/latest", "http://metadata.google.internal/computeMetadata")) {
            assertEquals("externalUrl", assertThrows(ApiException.class, () -> handler.validateHttpUrl("externalUrl", badUrl), badUrl).field());
            Map<String, Object> sim = handler.simulateExternal(badUrl, 500, "alice", "bi", "rg_bi", "ADHOC", "NONE", "bi", List.of("bi", "adhoc"), "SELECT 1");
            assertEquals("FALLBACK_ERROR", sim.get("guardrailStatus"));
            assertEquals("bi", sim.get("effectiveRoutingGroup"));
        }
        handler.validateHttpUrl("externalUrl", "http://10.0.1.5:8080/route");
        handler.validateHttpUrl("externalUrl", "http://trino-router.default.svc.cluster.local:8080/route");

        // Tenant admin cannot use timeoutMsOverride on POST /api/v1/trino-routing/dry-run.
        SessionService sessions = new SessionService(() -> new byte[32], Set.of("root"), Clock.systemUTC());
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, Clock.systemUTC()),
                a -> new ConsoleUser(a, "root".equals(a), "li".equals(a) ? Set.of("bi") : Set.of()));
        Javalin app = WebServer.create(guard::check, router -> handler.register(router, new Restorers()), _ -> {});
        String liCookie = SessionService.COOKIE_NAME + "=" + sessions.encode(sessions.start("li"));
        JavalinTest.test(app, (_, client) -> {
            HttpResponse<String> refused = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/trino-routing/dry-run"))
                    .header("Cookie", liCookie)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"account\":\"zhang\",\"timeoutMsOverride\":5000}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode(), refused.body());
            assertEquals("PLATFORM_ADMIN_ONLY", Json.tryParse(refused.body()).path("code").asText());

            // Account path traversal rejected before hitting DB or EnterpriseDirectory.
            HttpResponse<String> badAcc = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/trino-routing/dry-run"))
                    .header("Cookie", liCookie)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"account\":\"../admin\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badAcc.statusCode(), badAcc.body());
            assertEquals("account", Json.tryParse(badAcc.body()).path("field").asText());
        });

        // Live HTTP tests for lowercase header, oversized response body, and Semaphore(4) concurrency cap.
        CountDownLatch slowEntered = new CountDownLatch(4);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        HttpServer srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        srv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        srv.createContext("/lowercase-tag", ex -> {
            byte[] body = "{\"routingGroup\":\"adhoc\",\"externalHeaders\":{\"x-trino-client-tags\":\"uqp.vip=P0\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.createContext("/huge", ex -> {
            byte[] body = ("{\"routingGroup\":\"adhoc\",\"pad\":\"" + "x".repeat(300 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.createContext("/slow", ex -> {
            slowEntered.countDown();
            try {
                releaseSlow.await(5, TimeUnit.SECONDS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"routingGroup\":\"adhoc\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();

            Map<String, Object> lcTag = handler.simulateExternal(base + "/lowercase-tag", 2000, "alice", "bi", "rg_bi", "ADHOC", "NONE", "bi", List.of("bi", "adhoc"), "SELECT 1");
            assertEquals("REJECTED_FORBIDDEN_TAG", lcTag.get("guardrailStatus"));
            assertEquals("bi", lcTag.get("effectiveRoutingGroup"));

            Map<String, Object> huge = handler.simulateExternal(base + "/huge", 2000, "alice", "bi", "rg_bi", "ADHOC", "NONE", "bi", List.of("bi", "adhoc"), "SELECT 1");
            assertEquals("FALLBACK_ERROR", huge.get("guardrailStatus"));
            assertEquals("bi", huge.get("effectiveRoutingGroup"));

            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Map<String, Object>>> inFlight = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    inFlight.add(pool.submit(() -> handler.simulateExternal(base + "/slow", 5000, "alice", "bi", "rg_bi", "ADHOC", "NONE", "bi", List.of("bi", "adhoc"), "SELECT 1")));
                }
                assertTrue(slowEntered.await(5, TimeUnit.SECONDS), "4 permits acquired");
                Map<String, Object> fifth = handler.simulateExternal(base + "/slow", 5000, "alice", "bi", "rg_bi", "ADHOC", "NONE", "bi", List.of("bi", "adhoc"), "SELECT 1");
                assertEquals("FALLBACK_ERROR", fifth.get("guardrailStatus"));
                assertTrue(String.valueOf(fifth.get("guardrailReason")).contains("并发已达上限"), String.valueOf(fifth));
                releaseSlow.countDown();
                for (Future<Map<String, Object>> f : inFlight) {
                    assertEquals("APPLIED", f.get(5, TimeUnit.SECONDS).get("guardrailStatus"));
                }
            }
        }
        finally {
            releaseSlow.countDown();
            srv.stop(0);
        }
    }

    @Test
    void sparkPoolProbeBlocksCloudMetadataAndSanitizesIoExceptions()
            throws Exception
    {
        ProtectionHandler handler = new ProtectionHandler(null, new AuditLog());
        for (String blocked : List.of(
                "sc://169.254.169.254:15002",
                "sc://metadata.google.internal:15002")) {
            ApiException ex = assertThrows(ApiException.class, () -> handler.probeSparkEndpoint(blocked), blocked);
            assertEquals("endpoint", ex.field());
        }

        // Find an ephemeral closed local port and verify loopback probe works and IOException message is sanitized.
        int closedPort;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = ss.getLocalPort();
        }
        Map<String, Object> res = handler.probeSparkEndpoint("sc://127.0.0.1:" + closedPort);
        assertEquals(false, res.get("reachable"));
        String msg = String.valueOf(res.get("message"));
        assertFalse(msg.contains("Connection refused"), "must not leak raw OS IOException text: " + msg);
        assertTrue(msg.contains("拒绝连接") || msg.contains("不可达"), msg);
    }

    @Test
    void trinoBackstopSyncCacheUsesTtlAndBoundsConcurrencyWithSemaphore2()
            throws Exception
    {
        AtomicLong now = new AtomicLong(0);
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch twoEntered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean hold = new AtomicBoolean(false);

        TrinoBackstopHandler handler = new TrinoBackstopHandler(null, new AuditLog(), null, c -> {
            calls.incrementAndGet();
            int cur = active.incrementAndGet();
            maxActive.accumulateAndGet(cur, Math::max);
            try {
                if (hold.get()) {
                    twoEntered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return TrinoBackstopWriter.Sync.IN_SYNC;
            }
            finally {
                active.decrementAndGet();
            }
        }, TimeUnit.SECONDS.toNanos(10), now::get);

        Cluster c1 = new Cluster("trino-1", "env1", TrinoBackstop.suggested(700));
        assertEquals(TrinoBackstopWriter.Sync.IN_SYNC, handler.checkSync(c1, "http://t1:8080"));
        assertEquals(1, calls.get());
        // Within 10s TTL -> cache hit!
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
        assertEquals(TrinoBackstopWriter.Sync.IN_SYNC, handler.checkSync(c1, "http://t1:8080"));
        assertEquals(1, calls.get());
        // Past 10s TTL -> recomputed!
        now.addAndGet(TimeUnit.SECONDS.toNanos(6));
        assertEquals(TrinoBackstopWriter.Sync.IN_SYNC, handler.checkSync(c1, "http://t1:8080"));
        assertEquals(2, calls.get());
        // Invalidation clears cache immediately!
        handler.invalidateSyncCache("trino-1");
        assertEquals(TrinoBackstopWriter.Sync.IN_SYNC, handler.checkSync(c1, "http://t1:8080"));
        assertEquals(3, calls.get());

        // Concurrency bounded to 2 across distinct clusters.
        hold.set(true);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<TrinoBackstopWriter.Sync>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Cluster ci = new Cluster("trino-p-" + i, "env" + i, TrinoBackstop.suggested(700));
                futures.add(pool.submit(() -> handler.checkSync(ci, "http://t" + ci.cluster() + ":8080")));
            }
            assertTrue(twoEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertEquals(2, maxActive.get(), "Semaphore(2) must cap concurrent writer.check calls");
            release.countDown();
            for (Future<TrinoBackstopWriter.Sync> f : futures) {
                assertEquals(TrinoBackstopWriter.Sync.IN_SYNC, f.get(5, TimeUnit.SECONDS));
            }
            assertEquals(2, maxActive.get());
        }
        finally {
            release.countDown();
        }
    }

    @Test
    void overviewCacheSkipsErrorsAndRespectsTenantSetChanges()
            throws Exception
    {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        Path signDir = tempDir.resolve("ov-sign-keys");
        Files.createDirectories(signDir);
        Files.writeString(signDir.resolve("k1.key"),
                "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(kp.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");

        AtomicBoolean failGateway = new AtomicBoolean(true);
        AtomicInteger gwHits = new AtomicInteger();
        HttpServer gw = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gw.createContext("/uqp/v1/usage", ex -> {
            gwHits.incrementAndGet();
            if (failGateway.get()) {
                byte[] err = "{\"code\":\"USAGE_UNAVAILABLE\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            byte[] ok = "{\"trinoConcurrency\":2,\"sparkConcurrency\":1}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        gw.start();
        try {
            GatewayClient gwClient = new GatewayClient("http://127.0.0.1:" + gw.getAddress().getPort(), CLIENT, new ServiceTokenService(signDir, "k1"));
            OverviewHandler handler = new OverviewHandler(null, gwClient, 30);
            Tenant bi = new Tenant("bi", "BI", 10, 4, List.of("bi"), List.of("pool-a"), List.of("li"));
            OverviewHandler.Data data = new OverviewHandler.Data(List.of(bi), Map.of(), List.of(), List.of(),
                    Map.of("pendingApprovals", 0L, "deliveryPendingApprovals", 0L), "OFF");

            ConsoleUser liBoth = new ConsoleUser("li", false, Set.of("bi", "ads"));
            // 1. Gateway error -> payload must NOT be cached.
            handler.overview(liBoth, null, () -> data);
            assertEquals(1, gwHits.get());

            // 2. Gateway recovers -> second call hits gateway and caches healthy payload.
            failGateway.set(false);
            handler.overview(liBoth, null, () -> data);
            assertEquals(2, gwHits.get());

            // 3. Same user with same tenants -> cached hit (no new gateway hit).
            handler.overview(new ConsoleUser("li", false, Set.of("ads", "bi")), null, () -> data);
            assertEquals(2, gwHits.get());

            // 4. Tenant membership changed -> different cache key, misses cache!
            handler.overview(new ConsoleUser("li", false, Set.of("bi")), null, () -> data);
            assertEquals(3, gwHits.get());
        }
        finally {
            gw.stop(0);
        }
    }

    @Test
    void sessionRateLimiterEvictionIsSafeUnderConcurrentMutations()
            throws Exception
    {
        SessionService sessions = new SessionService(() -> new byte[32], Set.of(), Clock.systemUTC());
        SessionHandler handler = new SessionHandler(
                sessions, new ConsoleUsers(null, _ -> false), new SsoClient("", "uqp-gateway", CLIENT),
                30, ZoneOffset.UTC, null, Clock.systemUTC(), 1000, 64, _ -> false);

        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int tid = t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 200; i++) {
                        handler.enforceRateLimit("10.0." + tid + "." + (i % 100));
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void consoleOidcServiceSupportsPkceStateReplayProtectionAndRedirectSanitization()
            throws Exception
    {
        var cfg = new io.uqp.console.ConsoleConfig.OidcConfig(
                "https://idp.example.com",
                "https://idp.example.com/oauth2/authorize",
                "https://idp.example.com/oauth2/token",
                "https://idp.example.com/oauth2/userinfo",
                "uqp-console",
                "secret-1",
                "https://console.example.com/api/v1/auth/oidc/callback",
                "openid profile",
                false);
        var oidc = new io.uqp.console.auth.ConsoleOidcService(cfg, new SsoClient("", "uqp-gateway", CLIENT), CLIENT);
        assertTrue(oidc.isEnabled());
        assertFalse(oidc.allowTokenLogin());

        var loginAttempt = oidc.beginLoginAttempt("https://console.example.com", "https://evil.example.com/phish");
        String url = loginAttempt.authorizeUrl();
        assertTrue(url.startsWith("https://idp.example.com/oauth2/authorize?"));
        assertTrue(url.contains("code_challenge_method=S256"));
        assertTrue(url.contains("nonce="));
        assertTrue(loginAttempt.setCookieHeader().startsWith(io.uqp.console.auth.ConsoleOidcService.STATE_COOKIE_NAME + "="));
        assertTrue(loginAttempt.setCookieHeader().contains("HttpOnly"));

        // Open-redirect sanitization (external URL, protocol-relative, backslash)
        assertEquals("/ui/", io.uqp.console.auth.ConsoleOidcService.sanitizeRedirect("https://evil.example.com"));
        assertEquals("/ui/", io.uqp.console.auth.ConsoleOidcService.sanitizeRedirect("//evil.example.com"));
        assertEquals("/ui/", io.uqp.console.auth.ConsoleOidcService.sanitizeRedirect("/\\evil.example.com"));
        assertEquals("/ui/#/gov-tenants", io.uqp.console.auth.ConsoleOidcService.sanitizeRedirect("/ui/#/gov-tenants"));

        // Invalid/missing state cookie rejected with 401
        ApiException invalidState = assertThrows(ApiException.class, () -> oidc.handleCallback("code-1", "unknown-state", null));
        assertEquals(401, invalidState.status());
        ApiException badCookie = assertThrows(ApiException.class, () -> oidc.handleCallback("code-1", "unknown-state", "forged.jwt.token"));
        assertEquals(401, badCookie.status());

        // When allowTokenLogin=false, POST /api/v1/session rejects token login with 403
        SessionService sessions = new SessionService(() -> new byte[32], Set.of("root"), Clock.systemUTC());
        SessionHandler sessionHandler = new SessionHandler(
                sessions, new ConsoleUsers(null, "root"::equals), new SsoClient("", "uqp-gateway", CLIENT),
                30, ZoneOffset.UTC, null, Clock.systemUTC(), 100, 64, _ -> false, oidc);
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tempDir, Clock.systemUTC()),
                a -> new ConsoleUser(a, "root".equals(a), Set.of()));
        Javalin app = WebServer.create(guard::check, sessionHandler::register, _ -> {});
        JavalinTest.test(app, (_, client) -> {
            HttpResponse<String> cfgResp = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/auth/config"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cfgResp.statusCode());
            assertTrue(Json.tryParse(cfgResp.body()).path("oidcEnabled").asBoolean());
            assertFalse(Json.tryParse(cfgResp.body()).path("allowTokenLogin").asBoolean());

            HttpResponse<String> tokenDenied = CLIENT.send(HttpRequest.newBuilder(URI.create(client.getOrigin() + "/api/v1/session"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"any\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, tokenDenied.statusCode(), tokenDenied.body());
            assertEquals("TOKEN_LOGIN_DISABLED", Json.tryParse(tokenDenied.body()).path("code").asText());
        });
    }

    @Test
    void workspaceInternalHandlerFailsClosedWhenHrUnavailableAndReusesFreshCache()
            throws Exception
    {
        AtomicBoolean hrDown = new AtomicBoolean(true);
        AtomicReference<String> hrBody = new AtomicReference<>("{\"deptPath\":[\"corp\",\"finance\",\"risk\"]}");
        HttpServer hr = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hr.createContext("/employees/", exchange -> {
            if (hrDown.get()) {
                exchange.sendResponseHeaders(503, -1);
            }
            else {
                byte[] body = hrBody.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        hr.start();
        try {
            var dir = new io.uqp.console.clients.EnterpriseDirectory("http://127.0.0.1:" + hr.getAddress().getPort(), "", CLIENT);
            WorkspaceInternalHandler handler = new WorkspaceInternalHandler(null, null, dir, null, 10, ZoneOffset.UTC);

            // 1. Cold start + HR 503 -> must fail closed with 503 HR_UNAVAILABLE (never fall back to public!)
            ApiException ex = assertThrows(ApiException.class, () -> handler.resolveDeptPath("alice"));
            assertEquals(503, ex.status());
            assertEquals("HR_UNAVAILABLE", ex.code());

            // 2. HR recovers -> returns deptPath and populates 5-min cache
            hrDown.set(false);
            assertEquals(List.of("corp", "finance", "risk"), handler.resolveDeptPath("alice"));

            // A malformed HTTP 200 must neither replace the good path nor route a new user to public.
            for (String body : List.of("not-json", "{}", "{\"deptPath\":{}}", "{\"deptPath\":[1]}", "{\"deptPath\":[\" \"]}")) {
                hrBody.set(body);
                assertEquals(List.of("corp", "finance", "risk"), handler.resolveDeptPath("alice"));
                assertEquals(503, assertThrows(ApiException.class, () -> handler.resolveDeptPath("bob")).status());
            }
            hrBody.set("{\"deptPath\":[]}");
            assertEquals(List.of(), handler.resolveDeptPath("unassigned"));

            // 3. HR fails again -> reuses recent cached deptPath for alice, while uncached bob still fails closed with 503
            hrDown.set(true);
            assertEquals(List.of("corp", "finance", "risk"), handler.resolveDeptPath("alice"));
            ApiException bobEx = assertThrows(ApiException.class, () -> handler.resolveDeptPath("bob"));
            assertEquals(503, bobEx.status());
            assertEquals("HR_UNAVAILABLE", bobEx.code());
        }
        finally {
            hr.stop(0);
        }
    }
}
