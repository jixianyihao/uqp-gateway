package io.uqp.workspace;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.WorkspaceConfig.JupyterConfig;
import io.uqp.workspace.WorkspaceConfig.OidcConfig;
import io.uqp.workspace.WorkspaceConfig.SparkConnectConfig;
import io.uqp.workspace.WorkspaceConfig.SpillConfig;
import io.uqp.workspace.auth.OidcAuthService;
import io.uqp.workspace.auth.SecurityGuards;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.analytics.JupyterInstanceClient;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.SparkEtlClient;
import io.uqp.workspace.proxy.ConsoleApiProxy;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.ResourceAclService;
import io.uqp.workspace.support.SpillStorage;
import io.uqp.workspace.support.WorkspaceMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionHardeningAndBackendsTest
{
    @Test
    void outboundUrlGuardBlocksRfc1918LoopbackCgnatAndHonorsAllowlist()
    {
        for (String blocked : List.of(
                "http://127.0.0.1:8080/hook",
                "http://10.0.0.1/internal",
                "http://172.16.5.4/internal",
                "http://192.168.1.10/webhook",
                "http://100.64.0.1/cgnat",
                "http://169.254.169.254/latest/meta-data",
                "http://metadata.google.internal/v1")) {
            WorkspaceApiException ex = assertThrows(WorkspaceApiException.class, () -> OutboundUrlGuard.validate(blocked, Set.of()));
            assertEquals(400, ex.status());
            assertEquals("SSRF_BLOCKED", ex.body().get("code"));
        }

        // Explicitly allowlisted internal service suffix is allowed
        URI allowed = OutboundUrlGuard.validate("http://notify.uqp.svc.cluster.local:8080/hook", Set.of(".uqp.svc.cluster.local"));
        assertEquals("notify.uqp.svc.cluster.local", allowed.getHost());

        // Unresolvable host outside allowlist must fail-closed
        WorkspaceApiException unresolvable = assertThrows(WorkspaceApiException.class,
                () -> OutboundUrlGuard.validate("https://nonexistent.uqp-test.invalid/hook", Set.of()));
        assertEquals("SSRF_BLOCKED", unresolvable.body().get("code"));

        // Cloud metadata remains ALWAYS blocked even when allowlist is set
        WorkspaceApiException meta = assertThrows(WorkspaceApiException.class,
                () -> OutboundUrlGuard.validate("http://169.254.169.254/latest/meta-data", Set.of("169.254.169.254")));
        assertEquals("SSRF_BLOCKED", meta.body().get("code"));
    }

    @Test
    void spillStorageLocalAndS3SigV4Roundtrip(@TempDir Path dir)
            throws Exception
    {
        SpillStorage local = new SpillStorage.LocalSpillStorage(dir, null);
        byte[] sample = "[1,\"华东\"]\n[2,\"华南\"]\n".getBytes(StandardCharsets.UTF_8);
        local.put("exec-local-1", sample);
        assertTrue(local.exists("exec-local-1"));
        assertArrayEquals(sample, local.get("exec-local-1").orElseThrow());
        local.delete("exec-local-1");
        assertFalse(local.exists("exec-local-1"));

        // S3 SigV4 test against local stub server
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicReference<String> seenAuth = new AtomicReference<>("");
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", ex -> {
            seenAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String key = ex.getRequestURI().getPath();
            switch (ex.getRequestMethod()) {
                case "PUT" -> {
                    store.put(key, ex.getRequestBody().readAllBytes());
                    sendBytes(ex, 200, new byte[0]);
                }
                case "GET" -> {
                    byte[] val = store.get(key);
                    sendBytes(ex, val == null ? 404 : 200, val == null ? new byte[0] : val);
                }
                case "HEAD" -> sendBytes(ex, store.containsKey(key) ? 200 : 404, new byte[0]);
                case "DELETE" -> {
                    store.remove(key);
                    sendBytes(ex, 204, new byte[0]);
                }
                default -> sendBytes(ex, 405, new byte[0]);
            }
        });
        s3.start();
        try {
            String endpoint = "http://127.0.0.1:" + s3.getAddress().getPort();
            SpillConfig cfg = new SpillConfig("s3", dir, endpoint, "uqp-bucket", "us-east-1", "spills", "AKIA_TEST", "SECRET_TEST");
            SpillStorage s3Storage = SpillStorage.create(cfg, null, HttpClient.newHttpClient());
            s3Storage.put("exec-s3-1", sample);
            assertTrue(seenAuth.get().startsWith("AWS4-HMAC-SHA256 Credential=AKIA_TEST/"));
            assertTrue(s3Storage.exists("exec-s3-1"));
            assertArrayEquals(sample, s3Storage.get("exec-s3-1").orElseThrow());
            s3Storage.delete("exec-s3-1");
            assertFalse(s3Storage.exists("exec-s3-1"));
        }
        finally {
            s3.stop(0);
        }
    }

    @Test
    void oidcPkceS256GeneratesValidChallengeAndRejectsStateReplay()
            throws Exception
    {
        AtomicReference<String> capturedVerifier = new AtomicReference<>("");
        HttpServer idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        idp.createContext("/token", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            for (String pair : body.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2 && "code_verifier".equals(kv[0])) {
                    capturedVerifier.set(URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
                }
            }
            sendJson(ex, 401, "{\"error\":\"simulated_end\"}");
        });
        idp.start();
        try {
            String base = "http://127.0.0.1:" + idp.getAddress().getPort();
            OidcConfig cfg = new OidcConfig(base, base + "/authorize", base + "/token", "", "uqp-ws", "sec", base + "/cb", "openid profile", false);
            byte[] key = "uqp-test-session-secret-key-32bytes!".getBytes(StandardCharsets.UTF_8);
            WorkspaceAuth auth = new WorkspaceAuth(key, null, null, null, base + "/sso", "uqp", HttpClient.newHttpClient(), Clock.systemUTC());
            OidcAuthService oidc = new OidcAuthService(cfg, auth, null, HttpClient.newHttpClient());
            assertTrue(oidc.isEnabled());
            assertFalse(oidc.allowTokenLogin());

            String redirect = oidc.beginLogin("https://ws.uqp.local", "/sql");
            assertTrue(redirect.contains("code_challenge_method=S256"));
            String state = extractQueryParam(redirect, "state");
            String challenge = extractQueryParam(redirect, "code_challenge");
            assertFalse(state.isBlank());
            assertFalse(challenge.isBlank());

            // Callback invokes token endpoint with matching PKCE verifier, and consumes state
            assertThrows(WorkspaceApiException.class, () -> oidc.handleCallback("code-123", state));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(capturedVerifier.get().getBytes(StandardCharsets.US_ASCII));
            String recomputed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
            assertEquals(challenge, recomputed);

            // Backslash redirectAfter must be sanitized to "/"
            String badNext = oidc.beginLogin("https://ws.uqp.local", "/\\evil.com");
            assertFalse(badNext.contains("evil.com"));

            // Replaying the same state must fail with 401 OIDC_INVALID_STATE
            WorkspaceApiException replay = assertThrows(WorkspaceApiException.class, () -> oidc.handleCallback("code-123", state));
            assertEquals(401, replay.status());
            assertEquals("OIDC_INVALID_STATE", replay.body().get("code"));
        }
        finally {
            idp.stop(0);
        }
    }

    @Test
    void prometheusMetricsAndAclRankWork()
    {
        WorkspaceMetrics metrics = new WorkspaceMetrics(null, () -> 3);
        metrics.recordHttp("GET", 200, 12);
        metrics.recordHttp("POST", 403, 4);
        metrics.recordSql("SUCCEEDED", 250);
        metrics.recordResultCache(true);
        metrics.recordBackend("airflow", "success", 1200);
        metrics.recordSecurityBlock("csrf");

        String text = metrics.renderPrometheus();
        assertTrue(text.contains("uqp_workspace_http_requests_total"));
        assertTrue(text.contains("uqp_workspace_sql_executions_total"));
        assertTrue(text.contains("uqp_workspace_result_cache_total"));
        assertTrue(text.contains("uqp_workspace_backend_ops_total"));
        assertTrue(text.contains("uqp_workspace_security_blocks_total"));
        assertTrue(text.contains("uqp_workspace_active_sessions 3.0"));
        assertTrue(text.contains("jvm_memory_used_bytes"));

        assertEquals(1, ResourceAclService.rank("VIEWER"));
        assertEquals(2, ResourceAclService.rank("EDIT"));
        assertEquals(3, ResourceAclService.rank("OWNER"));
        assertEquals("EDITOR", ResourceAclService.normalizePermission("edit"));
    }

    @Test
    void airflowAndJupyterClientsTalkRealRestContracts()
            throws Exception
    {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/auth/token", ex -> sendJson(ex, 201, "{\"access_token\":\"shared-token\"}"));
        srv.createContext("/api/v2/monitor/health", ex -> sendJson(ex, 200, """
                {"metadatabase":{"status":"healthy"},"scheduler":{"status":"healthy"}}
                """));
        srv.createContext("/api/v2/dags", ex -> {
            if (!"Bearer shared-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                sendJson(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/logs/1")) {
                sendJson(ex, 200, """
                        {"content":[{"event":"[UQP-Airflow] Trino 子任务完成，返回 25 行"}],"continuation_token":null}
                        """);
            }
            else if (path.endsWith("/taskInstances")) {
                sendJson(ex, 200, """
                        {"task_instances":[{"dag_id":"uqp_workspace_runner","dag_run_id":"uqp_run_1","map_index":-1,
                        "task_id":"execute_uqp_workload","state":"success","try_number":1,"duration":1.2}]}
                        """);
            }
            else if (path.contains("/dagRuns/")) {
                sendJson(ex, 200, """
                        {"dag_id":"uqp_workspace_runner","dag_run_id":"uqp_run_1","state":"success",
                         "start_date":"2026-12-11T00:00:00Z","end_date":"2026-12-11T00:00:02Z"}
                        """);
            }
            else if (path.endsWith("/dagRuns")) {
                sendJson(ex, 200, """
                        {"dag_id":"uqp_workspace_runner","dag_run_id":"uqp_run_1","state":"queued"}
                        """);
            }
            else if ("PATCH".equals(ex.getRequestMethod())) {
                sendJson(ex, 200, "{\"dag_id\":\"uqp_workspace_runner\",\"is_paused\":false}");
            }
            else {
                sendJson(ex, 200, """
                        {"dag_id":"uqp_workspace_runner","description":"UQP DAG","is_paused":false,"is_stale":false,
                         "has_import_errors":false,"scheduling_state":"active"}
                        """);
            }
        });
        srv.createContext("/api/status", ex -> sendJson(ex, 200, "{\"connections\":1,\"started\":\"2026-12-11T00:00:00Z\"}"));
        srv.createContext("/api/kernels", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                sendJson(ex, 201, "{\"id\":\"kern-1\",\"name\":\"python3\",\"execution_state\":\"idle\"}");
            }
            else {
                sendJson(ex, 200, "[{\"id\":\"kern-1\",\"name\":\"python3\",\"execution_state\":\"idle\"}]");
            }
        });
        srv.createContext("/api/contents", ex -> sendJson(ex, 200, "{\"content\":[{\"name\":\"quickstart.ipynb\",\"path\":\"quickstart.ipynb\",\"type\":\"notebook\"}]}"));
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            HttpClient http = HttpClient.newHttpClient();
            AirflowClient af = new AirflowClient(new AirflowConfig(base, "admin", "secret", "uqp_workspace_runner", "http://airflow.local"), http);
            Map<String, Object> st = af.status();
            assertEquals(true, st.get("healthy"));
            assertEquals(1, st.get("dagCount"));

            Map<String, Object> trig = af.triggerDagRun("uqp_workspace_runner", "uqp_run_1", Map.of("tenant", "public"));
            assertEquals("uqp_run_1", trig.get("dagRunId"));
            Map<String, Object> waited = af.waitForDagRun("uqp_workspace_runner", "uqp_run_1", 10_000);
            assertEquals("success", waited.get("state"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tis = (List<Map<String, Object>>) waited.get("taskInstances");
            assertEquals(1, tis.size());
            assertTrue(String.valueOf(tis.getFirst().get("log")).contains("25 行"));

            JupyterInstanceClient jp = new JupyterInstanceClient(new JupyterConfig(base, "http://jupyter.local", "tok-123", "lab"), http);
            Map<String, Object> jst = jp.status("public", "alice");
            assertEquals(true, jst.get("healthy"));
            assertEquals("RUNNING", jst.get("state"));
            // Global shared token must NEVER be leaked in browser launch URL
            assertEquals("http://jupyter.local/lab", jst.get("publicUrl"));
            assertFalse(String.valueOf(jst.get("publicUrl")).contains("tok-123"));
            assertEquals(1, jp.listFiles("alice", "").size());
            // Path traversal must be rejected
            assertThrows(WorkspaceApiException.class, () -> jp.listFiles("alice", "../../etc/passwd"));
            // Shared lab mode must refuse blank kernelId kill-all
            WorkspaceApiException killAll = assertThrows(WorkspaceApiException.class, () -> jp.stopInstance("public", "alice", ""));
            assertEquals("KERNEL_ID_REQUIRED", killAll.code());

            // JupyterHub mode builds per-user isolated launch URL
            JupyterInstanceClient hub = new JupyterInstanceClient(new JupyterConfig(base, "http://hub.local", "hub-tok", "hub"), http);
            assertEquals("http://hub.local/user/alice/lab", hub.status("public", "alice").get("publicUrl"));
        }
        finally {
            srv.stop(0);
        }
    }

    @Test
    void optionalProxyOnlyExchangesConsoleCookies() throws Exception
    {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> forwarded = new AtomicReference<>();
        upstream.createContext("/api/v1/session", exchange -> {
            forwarded.set(exchange.getRequestHeaders().getFirst("Cookie"));
            exchange.getResponseHeaders().add("Set-Cookie", "uqp_console_session=next; Path=/");
            exchange.getResponseHeaders().add("Set-Cookie", "uqp_workspace_session=foreign; Path=/ws");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        upstream.start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            var proxy = new ConsoleApiProxy("http://127.0.0.1:" + upstream.getAddress().getPort(), http);
            var server = io.javalin.Javalin.create(cfg -> cfg.routes.get("/api/v1/session", proxy::forward)).start("127.0.0.1", 0);
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/v1/session"))
                        .header("Cookie", "uqp_workspace_session=private; uqp_console_session=admin; other=unrelated").build();
                var response = http.send(request, HttpResponse.BodyHandlers.discarding());
                assertEquals(204, response.statusCode());
                assertEquals("uqp_console_session=admin", forwarded.get());
                assertEquals(List.of("uqp_console_session=next; Path=/"), response.headers().allValues("Set-Cookie"));
            }
            finally {
                server.stop();
            }
        }
        finally {
            upstream.stop(0);
        }
    }

    @Test
    void securityGuardsEnforceCsrfOriginCookieRuleAndLoginRateLimit()
            throws Exception
    {
        WorkspaceMetrics metrics = new WorkspaceMetrics(null, () -> 0);
        SecurityGuards guards = new SecurityGuards(true, 2, false, null, metrics);
        io.javalin.Javalin server = io.javalin.Javalin.create(cfg -> {
            cfg.startup.showJavalinBanner = false;
            cfg.routes.exception(WorkspaceApiException.class, (e, ctx) -> ctx.status(e.status()).json(e.body()));
            cfg.routes.before(guards::verifyCsrf);
            cfg.routes.post("/ws/api/v1/write", ctx -> ctx.status(200).json(Map.of("ok", true)));
            cfg.routes.post("/api/v1/write", ctx -> ctx.status(200));
            cfg.routes.post("/ws/api/v1/auth/login", ctx -> {
                guards.checkLoginRateLimit(ctx, guards.resolveClientIp(ctx));
                ctx.status(200).json(Map.of("ok", true));
            });
        }).start("127.0.0.1", 0);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            // 1. Cookie-authenticated write with missing Origin/Referer is blocked
            var noOrigin = http.send(java.net.http.HttpRequest.newBuilder(URI.create(base + "/ws/api/v1/write"))
                    .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=dummy")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(403, noOrigin.statusCode());
            var mixed = HttpRequest.newBuilder(URI.create(base + "/api/v1/write"))
                    .header("Cookie", "uqp_console_session=admin")
                    .header("Authorization", "Bearer fixture")
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(403, http.send(mixed, HttpResponse.BodyHandlers.discarding()).statusCode());

            // 2. Cross-site Origin is blocked even with spoofed X-Forwarded-Host when trustProxyHeaders=false
            var spoofed = http.send(java.net.http.HttpRequest.newBuilder(URI.create(base + "/ws/api/v1/write"))
                    .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=dummy")
                    .header("Origin", "https://evil.example")
                    .header("X-Forwarded-Host", "evil.example")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(403, spoofed.statusCode());

            // 3. Same-origin write succeeds
            var sameOrigin = http.send(java.net.http.HttpRequest.newBuilder(URI.create(base + "/ws/api/v1/write"))
                    .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=dummy")
                    .header("Origin", base)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sameOrigin.statusCode());

            // 4. Login rate limit allows 2 per minute and returns 429 + Retry-After on the 3rd (ignoring spoofed X-Real-IP)
            for (int i = 1; i <= 3; i++) {
                var r = http.send(java.net.http.HttpRequest.newBuilder(URI.create(base + "/ws/api/v1/auth/login"))
                        .header("X-Real-IP", "10.0.0." + i)
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                if (i <= 2) {
                    assertEquals(200, r.statusCode());
                }
                else {
                    assertEquals(429, r.statusCode());
                    assertEquals("60", r.headers().firstValue("Retry-After").orElse(""));
                }
            }
        }
        finally {
            server.stop();
        }
    }

    private static String extractQueryParam(String url, String key)
    {
        String q = URI.create(url).getRawQuery();
        if (q == null) return "";
        for (String pair : q.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && key.equals(kv[0])) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static void sendJson(HttpExchange ex, int status, String body)
            throws IOException
    {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        sendBytes(ex, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendText(HttpExchange ex, int status, String body)
            throws IOException
    {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        sendBytes(ex, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange ex, int status, byte[] bytes)
            throws IOException
    {
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            ex.getResponseBody().write(bytes);
        }
        ex.close();
    }
}
