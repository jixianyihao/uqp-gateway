package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.redis.RedisClients;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.analytics.AnalyticsRoutes;
import io.uqp.workspace.domain.analytics.AnalyticsService;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.ResourceAclService;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
class AnalyticsResultAccessTest
{
    private static final String GRANT = """
            {"entries":[{"granteeId":"viewer","permission":"VIEWER"}]}
            """;
    private static final String ASK = "{\"question\":\"count orders\"}";
    private static final int VALUE = 78123456;
    private final String schema = "ws_analytics_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicInteger authzCalls = new AtomicInteger();
    private Jdbi db;
    private HttpServer upstream;
    private Javalin app;
    private WorkspaceAuth auth;
    private String viewer;
    private UnifiedJedis redis;
    private TrinoStatementBridge bridge;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception
    {
        PGSimpleDataSource data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres"));
        data.setPassword(System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", ""));
        Jdbi.create(data).useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        data.setCurrentSchema(schema);
        db = Jdbi.create(data);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();

        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String path = ex.getRequestURI().getPath();
            String user = path.substring(path.lastIndexOf('/') + 1);
            reply(ex, 200, Map.of("account", user, "tenant", user.equals("other") ? "hr" : "sales"));
        });
        upstream.createContext("/sso", ex -> reply(ex, 200, Map.of("active", true, "sub", "viewer")));
        upstream.createContext("/uqp/v1/authorize", ex -> {
            authzCalls.incrementAndGet();
            reply(ex, 200, Map.of("account", "viewer", "tenant", "sales", "allowed", isViewer(ex),
                    "fingerprint", "a".repeat(64)));
        });
        upstream.createContext("/v1/statement", ex -> reply(ex, isViewer(ex) ? 200 : 403, Map.of(
                "id", "fixture", "columns", List.of(Map.of("name", "total", "type", "bigint")),
                "data", List.of(List.of(VALUE)), "stats", Map.of("state", "FINISHED"))));
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        var console = new ConsoleInternalClient(url, Files.writeString(dir.resolve("token"), "fixture"), http);
        redis = RedisClients.open(System.getenv("UQP_WORKSPACE_TEST_REDIS_URI"), new GenericObjectPoolConfig<>(), 2000);
        auth = new WorkspaceAuth(new byte[32], null, redis, console, url + "/sso", "", http, Clock.systemUTC());
        viewer = auth.encodeCookie(auth.loginWithSsoToken("viewer-credential").cookie());
        bridge = new TrinoStatementBridge(url, Set.of(), http, db, 50, 90, dir);
        var workspace = new WorkspaceStore(db);
        var acl = new ResourceAclService(db);
        var store = new AnalyticsStore(db);
        var service = new AnalyticsService(store, workspace, auth, bridge, null, http);
        var routes = new AnalyticsRoutes(auth, store, service, null, acl, null);
        app = WorkspaceApp.createServer(auth, workspace, bridge, console, null, db, null, "", "",
                List.of(routes::register), null, null, acl, null, null, null).start("127.0.0.1", 0);
    }

    @AfterEach
    void stop()
    {
        try {
            if (app != null) app.stop();
            if (bridge != null) bridge.shutdown();
            if (viewer != null) auth.logout(viewer);
            if (redis != null) redis.close();
            if (upstream != null) upstream.stop(0);
            http.close();
        }
        finally {
            if (db != null) db.useHandle(h -> h.execute("DROP SCHEMA " + schema + " CASCADE"));
        }
    }

    @Test
    void oldAuditEventsCannotExposeResultsOrSqlLiterals()
    {
        WorkspaceStore store = new WorkspaceStore(db);
        store.audit("sales", "alice", "ALERT_EVALUATE", "alert", "alert-1", "127.0.0.1",
                Map.of("state", "TRIGGERED", "observedValue", VALUE));
        store.audit("sales", "alice", "RUN_QUERY", "statement", "query-1", "127.0.0.1",
                Map.of("sqlPrefix", "SELECT " + VALUE, "rowCount", VALUE, "readOnly", true));
        String audit = store.listAudit("sales", "admin", true, 100).toString();
        assertTrue(audit.contains("readOnly"));
        assertFalse(audit.contains(Integer.toString(VALUE)));
        assertFalse(audit.contains("TRIGGERED"));
    }

    @Test
    void onlyRecordedOwnersCanManageSharingAndInvalidReplacementsKeepExistingRules() throws Exception
    {
        String path = shared("/dashboards", "dashboard", "{\"name\":\"limited\"}");
        String permissions = "/acl/dashboard/" + path.substring(path.lastIndexOf('/') + 1);
        request("viewer", "PUT", permissions, "{\"owner\":\"viewer\",\"entries\":[]}", 403);
        request("stranger", "GET", permissions, null, 403);
        request("other", "GET", permissions, null, 404);
        request("alice", "PUT", permissions, "{}", 400);
        request("alice", "PUT", permissions, """
                {"entries":[{"granteeKind":"TENANT","granteeId":"other","permission":"VIEWER"}]}
                """, 400);
        request("stranger", "GET", path, null, 403);
        assertFalse(request("viewer", "GET", path, null, 200).path("canEdit").asBoolean());
        assertTrue(request("alice", "GET", permissions, null, 200).toString().contains("viewer"));
    }

    @Test
    void dashboardReturnsOnlyWidgetsRefreshedByThisViewer() throws Exception
    {
        String path = shared("/dashboards", "dashboard", """
                {"name":"dashboard","widgets":[
                    {"id":"one","cid":"10","sql":"SELECT total FROM orders"},
                    {"id":"two","cid":"10","sql":"SELECT total FROM refunds"}]}
                """);
        db.useHandle(h -> h.execute("""
                UPDATE ws_dashboard_widget SET last_result_json='{"rows":[["old-copy"]]}', last_error='old-copy'
                """));
        String widgetOne = request("alice", "GET", path, null, 200).at("/widgets/0/id").asText();
        assertTrue(widgetOne.startsWith("wdg-"), "server must mint widget id on create: " + widgetOne);
        String single = path + "/widgets/" + widgetOne + "/run";
        forbidden(path, single, "{}");
        request("stranger", "POST", path + "/refresh", "{}", 403);
        assertDefinition(path);
        JsonNode dashboard = run(single, "{}");
        assertEquals(VALUE, dashboard.at("/widgets/0/lastResult/rows/0/0").asInt());
        assertFalse(dashboard.at("/widgets/1").hasNonNull("lastResult"));
        JsonNode all = run(path + "/refresh", "{}");
        assertEquals(VALUE, all.at("/widgets/0/lastResult/rows/0/0").asInt());
        assertEquals(VALUE, all.at("/widgets/1/lastResult/rows/0/0").asInt());
        assertDefinition(path);
    }

    @Test
    void dashboardCannotExecutePrivateQueryViaSharedWidget() throws Exception
    {
        String id = (String) new WorkspaceStore(db).createQuery("sales", "alice", "private", "", "SELECT 61",
                null, "10", "sales", "daily", "TRINO", List.of()).get("id");
        String path = shared("/dashboards", "dashboard", """
                {"name":"private source","widgets":[{"id":"linked","cid":"10","queryId":"%s","sql":"SELECT 61"}]}
                """.formatted(id));
        String linkedId = request("alice", "GET", path, null, 200).at("/widgets/0/id").asText();
        assertTrue(linkedId.startsWith("wdg-"), "server must mint widget id on create: " + linkedId);
        String single = path + "/widgets/" + linkedId + "/run";
        request("viewer", "POST", single, "{}", 403);
        JsonNode blocked = run(path + "/refresh", "{}").at("/widgets/0");
        assertFalse(blocked.hasNonNull("lastResult"));
        assertTrue(blocked.hasNonNull("lastError"));
        assertFalse(blocked.toString().contains("SELECT 61"));
        assertEquals(0, authzCalls.get());
        request("alice", "PUT", "/acl/query/" + id, GRANT, 200);
        assertEquals(VALUE, run(single, "{}").at("/widgets/0/lastResult/rows/0/0").asInt());
        request("alice", "PUT", "/acl/query/" + id, "{\"entries\":[]}", 200);
        request("viewer", "POST", single, "{}", 403);
        assertEquals(1, authzCalls.get());
    }

    @Test
    void notebookDoesNotReplaySavedOutputsOrAcceptViewerEdits() throws Exception
    {
        String path = shared("/notebooks", "notebook", """
                {"name":"notebook","defaultCid":"10","cells":[
                    {"id":"one","content":"SELECT total FROM orders","readOnly":false,"lastResult":{"rows":[["old-copy"]]}},
                    {"id":"two","content":"SELECT total FROM refunds"}]}
                """);
        db.useHandle(h -> h.execute("""
                UPDATE ws_notebook_cell SET last_result_json='{"rows":[["old-copy"]]}',
                    last_error_json='{"message":"old-copy"}', last_row_count=100
                """));
        String cellOne = request("alice", "GET", path, null, 200).at("/cells/0/id").asText();
        assertTrue(cellOne.startsWith("cell-"), "server must mint cell id on create: " + cellOne);
        String single = path + "/cells/" + cellOne + "/run";
        forbidden(path, single, "{}");
        request("viewer", "POST", single, "{\"content\":\"SELECT 1\",\"readOnly\":false}", 403);
        assertDefinition(path);
        var response = run(single, "{}");
        assertEquals(VALUE, response.at("/execution/rows/0/0").asInt());
        assertEquals(VALUE, response.at("/notebook/cells/0/lastResult/rows/0/0").asInt());
        assertFalse(response.at("/notebook/cells/1").hasNonNull("lastResult"));
        assertDefinition(path);
    }

    @Test
    void genieHistoryNeverReturnsAnotherAnalysisOrAnOldAnswer() throws Exception
    {
        String path = shared("/genie/spaces", "genie", """
                {"name":"orders","cid":"10","tables":["sales.daily.orders"]}
                """);
        db.useHandle(h -> h.execute("""
                INSERT INTO ws_genie_message(id,space_id,tenant,account,question,answer_text,result_json,error_message)
                SELECT 'historic',id,tenant,owner,'old-copy','old-copy','{"rows":[["old-copy"]]}','old-copy' FROM ws_genie_space
                """));
        forbidden(path, path + "/ask", ASK);
        JsonNode answer = run(path + "/ask", ASK);
        assertEquals(VALUE, answer.at("/result/rows/0/0").asInt());
        assertEquals("viewer", answer.path("account").asText());
        assertDefinition(path);
        assertTrue(request("viewer", "GET", path, null, 200).path("messages").isEmpty());
    }

    @Test
    void alertHistoryAndListDoNotDiscloseValuesOrRawMessages() throws Exception
    {
        String path = shared("/alerts", "alert", """
                {"name":"volume","cid":"10","sql":"SELECT total FROM orders","threshold":10}
                """);
        db.useHandle(h -> {
            h.execute("UPDATE ws_alert SET last_value='old-copy'");
            h.execute("""
                    INSERT INTO ws_alert_event(alert_id, tenant, triggered_by, state, observed_value, message)
                    SELECT id, tenant, owner, 'TRIGGERED', 'old-copy', 'old-copy' FROM ws_alert
                    """);
        });
        forbidden(path, path + "/evaluate", "{}");
        request("stranger", "GET", path + "/events", null, 403);
        assertEquals(VALUE, run(path + "/evaluate", "{}").path("observedValue").asInt());
        assertDefinition(path);
        for (String route : List.of("/alerts", "/alerts/events", path + "/events")) {
            var response = request("viewer", "GET", route, null, 200);
            assertFalse(response.toString().contains(String.valueOf(VALUE)));
            if (route.endsWith("/events")) {
                assertEquals(2, response.path("events").size());
                for (JsonNode event : response.path("events")) {
                    assertEquals("CHECKED", event.path("state").asText());
                    assertFalse(event.hasNonNull("observedValue") || event.hasNonNull("message"));
                }
            }
        }
        assertTrue(request("stranger", "GET", "/alerts/events", null, 200).path("events").isEmpty());
    }

    private String shared(String collection, String kind, String body) throws Exception
    {
        String id = request("alice", "POST", collection, body, 201).path("id").asText();
        request("alice", "PUT", "/acl/" + kind + "/" + id, GRANT, 200);
        assertFalse(request("stranger", "GET", collection, null, 200).toString().contains(id));
        assertTrue(request("viewer", "GET", collection, null, 200).toString().contains(id));
        return collection + "/" + id;
    }

    private void assertDefinition(String path) throws Exception
    {
        for (String user : List.of("viewer", "alice")) {
            JsonNode definition = request(user, "GET", path, null, 200);
            assertFalse(definition.toString().contains(String.valueOf(VALUE)));
            for (String key : List.of("lastResult", "lastError", "lastRowCount", "lastValue")) {
                assertTrue(definition.findValues(key).stream().allMatch(JsonNode::isNull), key);
            }
        }
    }

    private void forbidden(String path, String run, String body) throws Exception
    {
        request("stranger", "GET", path, null, 403);
        request("stranger", "POST", run, body, 403);
        request("other", "GET", path, null, 404);
        assertEquals(0, authzCalls.get());
    }

    private JsonNode run(String path, String body) throws Exception
    {
        return request("viewer", "POST", path, body, 200);
    }

    private JsonNode request(String user, String method, String path, String body, int expected) throws Exception
    {
        Instant now = Instant.now();
        String cookie = user.equals("viewer") ? viewer :
                auth.encodeCookie(new WorkspaceAuth.SessionCookie(user, null, now, now.plusSeconds(120)));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1" + path))
                .header("Content-Type", "application/json")
                .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + cookie)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String context = user + " " + method + " " + path;
        assertEquals(expected, response.statusCode(), () -> context + " " + response.body());
        assertFalse(response.body().contains("old-copy") || response.body().contains("viewer-credential"), context);
        return WorkspaceJson.tryParse(response.body());
    }

    private static boolean isViewer(HttpExchange exchange)
    {
        var headers = exchange.getRequestHeaders();
        return "Bearer viewer-credential".equals(headers.getFirst("Authorization"))
                && "true".equals(headers.getFirst("X-Uqp-Read-Only"));
    }

    private static void reply(HttpExchange exchange, int status, Object result) throws IOException
    {
        byte[] bytes = WorkspaceJson.write(result).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
