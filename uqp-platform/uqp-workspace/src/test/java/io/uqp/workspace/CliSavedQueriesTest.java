package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.api.CliQueryRoutes;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ResultReader;
import io.uqp.workspace.store.WorkspaceStore;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import redis.clients.jedis.UnifiedJedis;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliSavedQueriesTest
{
    private static final String API = "/ws/api/v1/cli/queries";
    private static final String WEB = "/ws/api/v1/queries";
    private static final String ALLOWED = WorkspaceJson.write(Map.of(
            "allowed", true, "tenant", "tenant-a", "account", "alice", "fingerprint", "a".repeat(64)));
    private static final String SAVE = """
            {"name":"销售汇总","sql":"SELECT 12 AS total","description":"已付款订单","catalog":"sales",
             "schema":"daily","tags":["分析"]}
            """;
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpServer upstream;
    private Path testDirectory;
    private TrinoStatementBridge bridge;
    private WorkspaceAuth auth;
    private ConsoleInternalClient console;
    private Javalin app;
    private UnifiedJedis redis;
    private final AtomicReference<String> submitted = new AtomicReference<>();
    private final AtomicInteger executions = new AtomicInteger();
    private volatile String authorizedSql;
    private volatile String expectedToken = "alice";
    private volatile int authzStatus = 200;
    private volatile String authzBody = ALLOWED;

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception
    {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/uqp/v1/token", ex -> {
            String token = ex.getRequestHeaders().getFirst("Authorization").substring(7);
            if (!"POST".equals(ex.getRequestMethod()) || token.equals("service") || token.equals("revoked")) {
                reply(ex, token.equals("revoked") ? 401 : 403, "{}");
                return;
            }
            reply(ex, 200, WorkspaceJson.write(Map.of("account", token, "validUntil",
                    Instant.now().plusSeconds("expired".equals(token) ? -5 : 600).toString())));
        });
        upstream.createContext("/uqp/v1/catalogs", ex -> reply(ex, 200, """
                [{"cid":"10","catalog":"sales","engine":"TRINO"},{"cid":"10","catalog":"marketing","engine":"TRINO"}]
                """));
        upstream.createContext("/sso", ex -> reply(ex, 200, "{\"active\":true,\"sub\":\"alice\",\"aud\":\"uqp-gateway\"}"));
        upstream.createContext("/uqp/v1/authorize", ex -> {
            JsonNode payload = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (!validAnalysisRequest(ex) || payload == null || payload.size() != 1 || !payload.path("sql").isTextual()) {
                reply(ex, 400, "{}");
                return;
            }
            authorizedSql = payload.get("sql").asText();
            reply(ex, authzStatus, authzBody);
        });
        upstream.createContext("/v1/statement", ex -> {
            executions.incrementAndGet();
            String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!validAnalysisRequest(ex) || !sql.equals(authorizedSql)
                    || !WorkspaceJson.tryParse(authzBody).path("fingerprint").asText()
                            .equals(ex.getRequestHeaders().getFirst("X-Uqp-Expected-Fingerprint"))) {
                reply(ex, 403, "{}");
                return;
            }
            submitted.set(sql);
            reply(ex, 200, """
                    {"id":"test-01","columns":[{"name":"total","type":"bigint"}],"data":[[12]],"stats":{"state":"FINISHED"}}
                    """);
        });
        upstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String path = ex.getRequestURI().getPath();
            String user = path.substring(path.lastIndexOf('/') + 1);
            var identity = WorkspaceJson.MAPPER.createObjectNode();
            identity.put("account", user.equals("wrong") ? "alice" : user);
            identity.put("tenant", user.equals("other") ? "tenant-b" : "tenant-a");
            switch (user) {
                case "missing-tenant" -> identity.remove("tenant");
                case "bad-admin" -> identity.put("platformAdmin", "true");
                case "bad-scope" -> identity.putObject("adminTenants").put("value", "tenant-a");
                case "bad-entry" -> identity.putArray("adminTenants").add(42);
                case "bad-revocation" -> identity.put("revokedBefore", "yesterday");
            }
            reply(ex, 200, WorkspaceJson.write(identity));
        });
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        console = new ConsoleInternalClient(url, Files.writeString(dir.resolve("console-token"), "fixture"), http);
        if (System.getenv("UQP_WORKSPACE_TEST_REDIS_URI") != null) {
            redis = WorkspaceApp.openRedis(System.getenv("UQP_WORKSPACE_TEST_REDIS_URI"), new GenericObjectPoolConfig<>(), 2000);
        }
        auth = new WorkspaceAuth(new byte[32], null, redis, console, url + "/sso", "uqp-gateway", http, Clock.systemUTC());
        testDirectory = dir;
    }

    private boolean validAnalysisRequest(HttpExchange exchange)
    {
        var headers = exchange.getRequestHeaders();
        return "POST".equals(exchange.getRequestMethod())
                && ("Bearer " + expectedToken).equals(headers.getFirst("Authorization"))
                && "true".equals(headers.getFirst("X-Uqp-Read-Only"))
                && "10".equals(headers.getFirst("X-Uqp-Data-Source"))
                && "sales".equals(headers.getFirst("X-Trino-Catalog"))
                && "daily".equals(headers.getFirst("X-Trino-Schema"))
                && "uqp-workspace".equals(headers.getFirst("X-Trino-Source"))
                && headers.getFirst("X-Real-IP") != null;
    }

    private TrinoStatementBridge replica(Jdbi db, String pod)
    {
        return new TrinoStatementBridge("http://127.0.0.1:" + upstream.getAddress().getPort(),
                Set.of(), http, db, 50, 90, testDirectory.resolve(pod), redis, null, null, pod, 60);
    }

    private void start(Jdbi db)
    {
        bridge = replica(db, "web");
        WorkspaceStore store = new WorkspaceStore(db);
        app = WorkspaceApp.createServer(auth, store, bridge, console, null, db, null, "", "",
                List.of(new CliQueryRoutes(store, bridge, console)::register), null).start("127.0.0.1", 0);
    }

    @AfterEach
    void tearDown()
    {
        if (app != null) app.stop();
        if (bridge != null) bridge.shutdown();
        if (redis != null) redis.close();
        upstream.stop(0);
        http.close();
    }

    @Test
    void rejectsInvalidIdentitiesAndInputsBeforePersistence() throws Exception
    {
        start(null);
        for (String token : List.of("", "expired", "revoked")) {
            check(request("GET", API, token, null), 401);
        }
        check(request("GET", API, "service", null), 403);
        for (String token : List.of("wrong", "missing-tenant", "bad-admin", "bad-scope", "bad-entry", "bad-revocation")) {
            check(request("GET", API, token, null), 502);
            check(browser("GET", WEB, token, null), 503);
        }
        check(request("GET", WEB, "alice", null), 401);
        check(request("GET", API, "alice", null).header("Cookie", cookie("alice")), 401);
        check(request("GET", API, "alice", null).header("Cookie", "uqp_console_session=legacy"), 401);
        for (String bad : List.of("{}", SAVE.replace("SELECT 12", "DELETE FROM x"), SAVE.replace("sales", "missing"),
                SAVE.replace("\"catalog\":\"sales\"", "\"cid\":\"10\""), SAVE.replace("{", "{\"owner\":\"bob\","),
                SAVE.replace("{", "{\"tenant\":\"tenant-b\","), SAVE.replace("[\"分析\"]", "true"))) {
            check(request("POST", API, "alice", bad), 400);
        }
        check(request("POST", API, "alice", SAVE).header("Idempotency-Key", "no spaces"), 400);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void concurrentCreatesBrowserEditAndCliReread() throws Exception
    {
        withDatabase(db -> {
            start(db);
            HttpRequest create = request("POST", API, "alice", SAVE).header("Idempotency-Key", "batch-1").build();
            var requests = IntStream.range(0, 5).mapToObj(i -> http.sendAsync(create, HttpResponse.BodyHandlers.ofString())).toList();
            var responses = requests.stream().map(CompletableFuture::join).toList();
            assertEquals(1, responses.stream().filter(r -> r.statusCode() == 201).count(), responses.toString());
            assertEquals(4, responses.stream().filter(r -> r.statusCode() == 200).count());
            JsonNode first = WorkspaceJson.tryParse(responses.getFirst().body());
            String id = first.get("id").asText();
            assertTrue(responses.stream().allMatch(r -> id.equals(WorkspaceJson.tryParse(r.body()).get("id").asText())));
            assertEquals("alice", first.get("owner").asText());
            assertEquals("10", first.get("cid").asText());
            assertEquals("sales", first.get("catalog").asText());
            assertEquals(1, first.get("versions").size());
            assertEquals(1, new WorkspaceStore(db).listAudit("tenant-a", "alice", false, 10).size());
            JsonNode mine = check(browser("GET", WEB, "alice", null), 200).get("queries");
            assertEquals(1, mine.size());
            assertEquals("bd-cli", mine.get(0).get("source").asText());
            assertEquals(id, mine.get(0).get("id").asText());
            assertFalse(check(request("GET", API, "alice", null), 200).at("/queries/0").has("sql"));
            assertTrue(check(browser("GET", WEB, "bob", null), 200).get("queries").isEmpty());
            check(request("GET", API + "/" + id, "bob", null), 403);
            check(request("GET", API + "/" + id, "other", null), 404);
            String run = WEB + "/" + id + "/run";
            check(browser("POST", run, "bob", "{}"), 403);
            check(browser("POST", run, "other", "{}"), 404);
            check(browser("POST", run, "alice", "{\"sql\":\"SELECT 1\"}"), 400);
            check(browser("POST", run, "alice", "{\"readOnly\":false}"), 400);
            assertTrue(submitted.get() == null);
            check(request("POST", API, "alice", SAVE.replace("12", "13")).header("Idempotency-Key", "batch-1"), 409);
            check(browser("PUT", WEB + "/" + id, "alice", "{\"sql\":\"SELECT 13 AS total\"}"), 200);
            JsonNode latest = check(request("GET", API + "/" + id, "alice", null), 200);
            assertEquals(2, latest.get("versions").size());
            assertEquals("SELECT 13 AS total", latest.get("sql").asText());
            assertEquals(latest, check(request("POST", API, "alice", SAVE).header("Idempotency-Key", "batch-1"), 200));
            check(request("POST", API, "bob", SAVE).header("Idempotency-Key", "batch-1"), 201);
            check(request("POST", API, "other", SAVE), 201);
            check(request("POST", API, "other", SAVE), 200);
            JsonNode web = check(browser("POST", WEB, "alice", SAVE), 201);
            assertEquals("workspace", web.get("source").asText());
            assertEquals(2, check(request("GET", API, "alice", null), 200).get("queries").size());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void runsSavedDefinitionAsCurrentViewer() throws Exception
    {
        withDatabase(db -> {
            start(db);
            var login = http.send(request("POST", "/ws/api/v1/session", "", "{\"token\":\"alice\"}").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, login.statusCode(), login.body());
            String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
            try {
                String template = SAVE.replace("SELECT 12 AS total", "SELECT 5-${n} AS total, '${region}' AS region, 'update;a' AS label");
                String id = check(request("POST", API, "alice", template), 201).get("id").asText();
                String run = WEB + "/" + id + "/run";
                check(request("POST", run, "", "{}").header("Cookie", cookie), 400);
                String body = """
                        {"parameters":{"n":"-7","region":"O'Reilly"},"limit":1000}
                        """;
                check(request("POST", run, "", body.replace("-7", "1 OR TRUE")).header("Cookie", cookie), 400);
                JsonNode view = check(request("POST", run, "", body).header("Cookie", cookie), 202);
                assertTrue(view.path("readOnly").asBoolean());
                String poll = "/ws/api/v1/statements/" + view.get("id").asText();
                for (int i = 0; i < 100 && "RUNNING".equals(view.path("status").asText()); i++) {
                    Thread.sleep(30);
                    view = check(request("GET", poll, "", null).header("Cookie", cookie), 200);
                }
                assertEquals("SUCCEEDED", view.path("status").asText(), view.toString());
                assertEquals("SELECT 5- -7  AS total, 'O''Reilly' AS region, 'update;a' AS label", submitted.get());
                assertFalse(view.path("cacheHit").asBoolean());
                assertEquals(12, view.at("/rows/0/0").asInt());
                String download = poll + "/download?format=json";
                assertEquals(12, check(request("GET", download, "", null).header("Cookie", cookie), 200).at("/0/total").asInt());
                authzStatus = 403;
                authzBody = "{\"code\":\"TABLE_DENIED\",\"message\":\"revoked\"}";
                for (String path : List.of(poll, download)) {
                    check(request("GET", path, "", null).header("Cookie", cookie), 403);
                }
                JsonNode cancelled = check(request("DELETE", poll, "", null).header("Cookie", cookie), 200);
                assertFalse(cancelled.has("rows") || cancelled.has("columns") || cancelled.has("error"));
                check(request("POST", run, "", body).header("Cookie", cookie), 403);
                assertEquals(1, executions.get());
            }
            finally {
                auth.logout(cookie.substring(cookie.indexOf('=') + 1));
            }
        });
    }

    @Test
    void malformedFirstPageFailsExecutionAndPreviewWithoutExposingGatewayBody()
    {
        bridge = replica(null, "local");
        var page = new AtomicReference<String>();
        upstream.removeContext("/v1/statement");
        upstream.createContext("/v1/statement", ex -> reply(ex, 200, page.get()));
        for (String invalid : List.of("", "bad-json-private-value", "null", "[]", "{}", "{\"id\":42}",
                "{\"id\":\"q\"} {}", "{\"id\":\"q\",\"id\":\"r\"}", "{\"id\":\"q\",\"nextUri\":{}}",
                "{\"id\":\"q\",\"data\":{}}", "{\"id\":\"q\",\"data\":[1]}", "{\"id\":\"q\",\"columns\":{}}",
                "{\"id\":\"q\",\"columns\":[null]}")) {
            page.set(invalid);
            var failed = executePage("SELECT 1", true);
            assertEquals("FAILED", failed.status, invalid);
            assertEquals("INVALID_TRINO_PAGE", failed.error.code());
            assertEquals(502, failed.error.httpStatus());
            assertFalse(failed.error.message().contains("private-value"));
            var preview = assertThrows(WorkspaceApiException.class, this::previewPage);
            assertEquals(502, preview.status());
            assertEquals("INVALID_TRINO_PAGE", preview.code());
            assertFalse(preview.getMessage().contains("private-value"));
        }
    }

    @Test
    void invalidContinuationDiscardsPartialResultsAndRetryFetchesFreshPages()
    {
        bridge = replica(null, "local");
        String next = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/next";
        String sql = "SELECT total FROM daily.orders WHERE request_id = '" + UUID.randomUUID() + "'";
        var second = new AtomicReference<String>();
        var cancels = new AtomicInteger();
        upstream.removeContext("/v1/statement");
        upstream.createContext("/v1/statement", ex -> {
            executions.incrementAndGet();
            reply(ex, 200, """
                    {"id":"q","columns":[{"name":"total","type":"bigint"}],"data":[[12]],"nextUri":"%s"}
                    """.formatted(next));
        });
        upstream.createContext("/next", ex -> {
            if ("DELETE".equals(ex.getRequestMethod())) {
                cancels.incrementAndGet();
            }
            reply(ex, 200, second.get());
        });
        var invalidPages = List.of("", "{\"id\":\"q\",\"data\":[[", "{\"id\":\"other\"}", "{\"id\":\"q\",\"data\":[[1,2]]}");
        for (String invalid : invalidPages) {
            second.set(invalid);
            var failed = executePage(sql, false);
            assertEquals("FAILED", failed.status, invalid);
            assertEquals("INVALID_TRINO_PAGE", failed.error.code());
            assertEquals(0, failed.totalRows);
            assertTrue(failed.previewRows.isEmpty());
            assertFalse(failed.spillAvailable || failed.cacheHit);
            assertEquals("INVALID_TRINO_PAGE", assertThrows(WorkspaceApiException.class, this::previewPage).code());
        }
        assertEquals(2 * invalidPages.size(), cancels.get());
        second.set("{\"id\":\"q\",\"data\":[[13]],\"nextUri\":null}");
        var retried = executePage(sql, false);
        assertEquals("SUCCEEDED", retried.status);
        assertFalse(retried.cacheHit);
        assertEquals(List.of(List.of(12L), List.of(13L)), retried.previewRows);
        assertEquals(2 * invalidPages.size() + 1, executions.get());
    }

    @Test
    void validPagesWithoutRowsCanContinueAndFinish()
    {
        bridge = replica(null, "local");
        String next = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/next";
        upstream.removeContext("/v1/statement");
        upstream.createContext("/v1/statement", ex -> reply(ex, 200, """
                {"id":"q","nextUri":"%s","stats":{"state":"QUEUED"}}
                """.formatted(next)));
        upstream.createContext("/next", ex -> reply(ex, 200, """
                {"id":"q","columns":[{"name":"total","type":"bigint"}],"data":null,"stats":{"state":"FINISHED"}}
                """));
        var empty = executePage("SELECT 1 WHERE false", true);
        assertEquals("SUCCEEDED", empty.status);
        assertEquals(0, empty.totalRows);
        assertEquals(1, empty.columns.size());
        assertEquals(0, previewPage().get("rowCount"));
    }

    private TrinoStatementBridge.ExecutionSession executePage(String sql, boolean bypassCache)
    {
        return bridge.executeSync("tenant-a", "alice", expectedToken, "127.0.0.1", "",
                null, "summary", "10", "TRINO", "sales", "daily", sql, true, 50, 5_000L, bypassCache);
    }

    private Map<String, Object> previewPage()
    {
        return bridge.previewTable(expectedToken, "127.0.0.1", "", "10", "TRINO", "sales", "daily", "orders", 50);
    }

    @Test
    void authorizationMustMatchCallerAndHaveAnExplicitValidDecision()
    {
        bridge = replica(null, "local");
        for (String denied : List.of(ALLOWED.replace("alice", "bob"), ALLOWED.replace("tenant-a", "tenant-b"),
                ALLOWED.replace("true", "false"))) {
            authzBody = denied;
            assertEquals(403, assertThrows(WorkspaceApiException.class, () -> submit("SELECT 12", false)).status());
        }
        for (String invalid : List.of("not-json", "{}", "{\"allowed\":true}", ALLOWED.replace("a".repeat(64), "bad"))) {
            authzBody = invalid;
            assertEquals(503, assertThrows(WorkspaceApiException.class, () -> submit("SELECT 12", false)).status());
        }
        assertEquals(0, executions.get());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void cachedAndReplicatedResultsRequireFreshAuthorization() throws Exception
    {
        withDatabase(db -> {
            bridge = replica(db, "origin");
            var peer = replica(db, "peer");
            try {
                String sql = "SELECT 12 AS total FROM daily.orders WHERE request_id = '" + UUID.randomUUID() + "'";
                // A saved-query run must neither populate the shared cache nor consume an existing hit.
                assertFalse(completed(db, sql, true).cacheHit);
                var original = completed(db, sql, false);
                assertFalse(original.cacheHit);
                authorizedSql = null;
                var cached = completed(db, sql, false);
                assertTrue(cached.cacheHit);
                assertEquals(sql, authorizedSql);
                assertFalse(completed(db, sql, true).cacheHit);
                assertEquals(3, executions.get());

                // Prove reads use today's caller credential and the persisted SQL on a second pod.
                expectedToken = "alice-renewed";
                var reader = new ResultReader("tenant-a", "alice", expectedToken, "127.0.0.1", "");
                for (var node : List.of(bridge, peer)) {
                    authorizedSql = null;
                    assertReadDenied(node, original.id, new ResultReader("tenant-a", "bob", "bob", "127.0.0.1", ""), 403);
                    assertReadDenied(node, original.id, new ResultReader("tenant-b", "alice", expectedToken, "127.0.0.1", ""), 404);
                    assertNull(authorizedSql);
                    for (String id : List.of(original.id, cached.id)) {
                        authorizedSql = null;
                        assertEquals(12, WorkspaceJson.MAPPER.valueToTree(node.getSessionView(id, reader)).at("/rows/0/0").asInt());
                        assertEquals(sql, authorizedSql);
                        authorizedSql = null;
                        assertEquals("[12]", new String(node.readSpillForDownload(id, reader).jsonlBytes(), StandardCharsets.UTF_8).trim());
                        assertEquals(sql, authorizedSql);
                    }
                }

                for (int status : List.of(403, 503)) {
                    authzStatus = status;
                    authzBody = status == 403 ? "{\"code\":\"TABLE_DENIED\"}" : "{\"code\":\"AUTHZ_UNAVAILABLE\"}";
                    assertEquals(status, assertThrows(WorkspaceApiException.class, () -> submit(sql, false)).status());
                    for (var node : List.of(bridge, peer)) {
                        assertReadDenied(node, original.id, reader, status);
                        assertReadDenied(node, cached.id, reader, status);
                    }
                }
                authzStatus = 200;
                authzBody = ALLOWED.replace("a".repeat(64), "b".repeat(64));
                for (var node : List.of(bridge, peer)) {
                    assertReadDenied(node, original.id, reader, 403);
                    assertReadDenied(node, cached.id, reader, 403);
                }
                assertEquals(3, executions.get());
                assertFalse(completed(db, sql, false).cacheHit);
                assertEquals(4, executions.get());
            }
            finally {
                peer.shutdown();
            }
        });
    }

    private TrinoStatementBridge.ExecutionSession submit(String sql, boolean bypassCache)
    {
        return bridge.submit("tenant-a", "alice", expectedToken, "127.0.0.1", "",
                null, "summary", "10", "TRINO", "sales", "daily", sql, true, 50, bypassCache);
    }

    private TrinoStatementBridge.ExecutionSession completed(Jdbi db, String sql, boolean bypassCache) throws InterruptedException
    {
        var session = submit(sql, bypassCache);
        // Completion is persisted after cache and spill publication. The in-memory status alone can race those writes.
        for (int i = 0; i < 100; i++) {
            String status = db.withHandle(h -> h.createQuery("SELECT status FROM ws_query_execution WHERE id=:id")
                    .bind("id", session.id).mapTo(String.class).one());
            if (!"RUNNING".equals(status)) {
                assertEquals("SUCCEEDED", status, session.toView().toString());
                return session;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Result was not persisted for " + session.id);
    }

    private static void assertReadDenied(TrinoStatementBridge node, String id, ResultReader reader, int expected)
    {
        assertEquals(expected, assertThrows(WorkspaceApiException.class, () -> node.getSessionView(id, reader)).status());
        assertEquals(expected, assertThrows(WorkspaceApiException.class, () -> node.readSpillForDownload(id, reader)).status());
    }

    @FunctionalInterface
    private interface DatabaseTest
    {
        void run(Jdbi db) throws Exception;
    }

    private static void withDatabase(DatabaseTest test) throws Exception
    {
        String schema = "ws_test_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres"));
        data.setPassword(System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", ""));
        Jdbi db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            test.run(db);
        }
        finally {
            db.useHandle(h -> h.execute("DROP SCHEMA " + schema + " CASCADE"));
        }
    }

    private String cookie(String user)
    {
        Instant now = Instant.now();
        return WorkspaceAuth.COOKIE_NAME + "=" + auth.encodeCookie(new WorkspaceAuth.SessionCookie(user, "session", now, now.plusSeconds(60)));
    }

    private HttpRequest.Builder browser(String method, String path, String user, String body)
    {
        return request(method, path, "", body).header("Cookie", cookie(user));
    }

    private HttpRequest.Builder request(String method, String path, String user, String body)
    {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (!user.isEmpty()) request.header("Authorization", "Bearer " + user);
        return request;
    }

    private JsonNode check(HttpRequest.Builder request, int expected) throws Exception
    {
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return WorkspaceJson.tryParse(response.body());
    }

    private static void reply(HttpExchange exchange, int status, String json) throws IOException
    {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var body = exchange.getResponseBody()) {
            body.write(bytes);
        }
    }
}
