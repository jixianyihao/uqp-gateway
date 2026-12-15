package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.ai.AiGatewayService;
import io.uqp.workspace.domain.ai.AiRoutes;
import io.uqp.workspace.domain.ai.AiStore;
import io.uqp.workspace.domain.analytics.AnalyticsRoutes;
import io.uqp.workspace.domain.analytics.AnalyticsService;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.ResourceAclService;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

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
    private static final String FINGERPRINT = "datalake.terminal_ops.fold_fingerprint";
    private static final String ACTIVATIONS = "datalake.terminal_ops.device_activation";
    private static final String APPS = "datalake.terminal_ops.app_weekly";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int VALUE = 78123456;
    private final String schema = "ws_analytics_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> checkedSql = new CopyOnWriteArrayList<>();
    private final List<String> statements = new CopyOnWriteArrayList<>();
    private final List<String> describedTables = new CopyOnWriteArrayList<>();
    private volatile boolean denyTableAccess;
    private volatile boolean renameSuccesses;
    private Jdbi db;
    private HttpServer upstream;
    private Javalin app;
    private WorkspaceAuth auth;
    private String viewer;
    private UnifiedJedis redis;
    private TrinoStatementBridge bridge;

    @BeforeEach
    void start(@TempDir Path dir, TestInfo test) throws Exception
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
        upstream.createContext("/sso", ex -> reply(ex, 200, Map.of("active", true, "sub", "viewer", "aud", "uqp-gateway")));
        upstream.createContext("/uqp/v1/authorize", ex -> {
            var body = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            checkedSql.add(body.path("sql").asText());
            if (denyTableAccess) {
                reply(ex, 403, Map.of("code", "TABLE_DENIED", "message", "Table access revoked"));
                return;
            }
            reply(ex, 200, Map.of("account", "viewer", "tenant", "sales", "allowed", isViewer(ex),
                    "fingerprint", "a".repeat(64)));
        });
        upstream.createContext("/v1/statement", this::gatewayStatement);
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        var console = new ConsoleInternalClient(url, Files.writeString(dir.resolve("token"), "fixture"), http);
        redis = WorkspaceApp.openRedis(System.getenv("UQP_WORKSPACE_TEST_REDIS_URI"), new GenericObjectPoolConfig<>(), 2000);
        auth = new WorkspaceAuth(new byte[32], null, redis, console, url + "/sso", "uqp-gateway", http, Clock.systemUTC());
        viewer = auth.encodeCookie(auth.loginWithSsoToken("viewer-credential").cookie());
        bridge = test.getTags().contains("result-cache")
                ? new TrinoStatementBridge(url, Set.of(), http, db, 50, 90, dir, redis, null, null, schema, 60)
                : new TrinoStatementBridge(url, Set.of(), http, db, 50, 90, dir);
        var workspace = new WorkspaceStore(db);
        var acl = new ResourceAclService(db);
        var store = new AnalyticsStore(db);
        var service = new AnalyticsService(store, workspace, auth, bridge, null, http);
        var routes = new AnalyticsRoutes(auth, store, service, null, acl, null);
        var aiStore = new AiStore(db);
        var aiRoutes = new AiRoutes(auth, aiStore, new AiGatewayService(aiStore, auth, bridge, http, store::listAlerts));
        app = WorkspaceApp.createServer(auth, workspace, bridge, console, null, db, null, "", "",
                List.of(routes::register, aiRoutes::register), null, null, acl, null, null, null).start("127.0.0.1", 0);
    }

    private void gatewayStatement(HttpExchange ex) throws IOException
    {
        String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String normalized = sql.replace("\"", "").strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("describe ")) {
            String table = normalized.substring("describe ".length());
            describedTables.add(table);
            var fields = switch (table) {
                case FINGERPRINT -> List.of(List.of("dt", "date"), List.of("model", "varchar"), List.of("os_build", "varchar"),
                        List.of("attempts", "bigint"), List.of(renameSuccesses ? "new_successes" : "successes", "bigint"));
                case ACTIVATIONS -> List.of(List.of("dt", "date"), List.of("model", "varchar"),
                        List.of("launch_date", "date"), List.of("device_key", "varchar"));
                case APPS -> List.of(List.of("week_end", "date"), List.of("os_build", "varchar"),
                        List.of("app", "varchar"), List.of("device_key", "varchar"),
                        List.of("starts", "integer"), List.of("minutes_used", "integer"),
                        List.of("crashes", "integer"), List.of("anrs", "integer"));
                default -> List.of(List.of("total", "bigint"));
            };
            reply(ex, isViewer(ex) ? 200 : 403, Map.of("id", "schema",
                    "columns", List.of(Map.of("name", "Column", "type", "varchar"), Map.of("name", "Type", "type", "varchar")),
                    "data", fields, "stats", Map.of("state", "FINISHED")));
            return;
        }
        statements.add(sql);
        // Trino pages matching docs/product-demo/iceberg/fixtures.sql for 2026-12-07 through 2026-12-13.
        if (normalized.contains(ACTIVATIONS) && normalized.contains(" as activated")) {
            metricPage(ex, "model", "activated", List.of(List.of("OPPO Find X10", 34820),
                    List.of("OPPO Find X10 Pro", 21640), List.of("OPPO Find X10 Pro Max", 13780)));
            return;
        }
        if (normalized.contains(APPS) && normalized.contains(" as active")) {
            metricPage(ex, "app", "active", List.of(List.of("相机", 9632), List.of("相册", 9180),
                    List.of("浏览器", 8876), List.of("音乐", 6835), List.of("天气", 6198)));
            return;
        }
        if (normalized.contains(APPS) && normalized.contains(" as affected_pct")) {
            // 113 and 43 distinct affected devices, respectively, out of 4,816 active per build.
            metricPage(ex, "os_build", "affected_pct", List.of(List.of("B.31", 2.35), List.of("B.32", 0.89)));
            return;
        }
        if (normalized.contains(FINGERPRINT) && normalized.contains(" as pct")) {
            var model = Map.of("name", "model", "type", "varchar");
            var version = Map.of("name", "os_build", "type", "varchar");
            var pct = Map.of("name", "pct", "type", "double");
            boolean byVersion = normalized.contains("os_build");
            reply(ex, isViewer(ex) ? 200 : 403, Map.of("id", "rate-" + statements.size(),
                    "columns", byVersion ? List.of(model, version, pct) : List.of(model, pct),
                    "data", byVersion ? List.of(List.of("N", "V1", 97.5), Arrays.asList("N", "V2", null))
                            : List.of(List.of("N", 97.5)),
                    "stats", Map.of("state", "FINISHED")));
            return;
        }
        reply(ex, isViewer(ex) ? 200 : 403, Map.of("id", "fixture",
                "columns", List.of(Map.of("name", "total", "type", "bigint")),
                "data", List.of(List.of(VALUE)), "stats", Map.of("state", "FINISHED")));
    }

    private void metricPage(HttpExchange ex, String group, String value, List<?> data) throws IOException
    {
        reply(ex, isViewer(ex) ? 200 : 403, Map.of("id", "metric-" + statements.size(),
                "columns", List.of(Map.of("name", group, "type", "varchar"),
                        Map.of("name", value, "type", value.equals("affected_pct") ? "double" : "bigint")),
                "data", data, "stats", Map.of("state", "FINISHED")));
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
        assertTrue(checkedSql.isEmpty());
        request("alice", "PUT", "/acl/query/" + id, GRANT, 200);
        assertEquals(VALUE, run(single, "{}").at("/widgets/0/lastResult/rows/0/0").asInt());
        request("alice", "PUT", "/acl/query/" + id, "{\"entries\":[]}", 200);
        request("viewer", "POST", single, "{}", 403);
        assertEquals(1, checkedSql.size());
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
        assertEquals(List.of(answer.path("generatedSql").asText()), statements);
        assertEquals(statements, checkedSql);
        assertTrue(statements.getFirst().toLowerCase(Locale.ROOT).contains("count(*)"));
        assertDefinition(path);
        assertTrue(request("viewer", "GET", path, null, 200).path("messages").isEmpty());
    }

    private String fingerprintSpace() throws Exception
    {
        return shared("/genie/spaces", "genie", """
                {"name":"终端维测","cid":"10","engine":"TRINO","catalog":"datalake","schema":"terminal_ops",
                 "tables":["%s"]}
                """.formatted(FINGERPRINT));
    }

    private static String followUp(String question, JsonNode answer)
    {
        return WorkspaceJson.write(Map.of("question", question, "context", answer.at("/analysis/context")));
    }

    @Test
    void genieFollowUpPreservesShanghaiDayAndRateAndRechecksTableAccess() throws Exception
    {
        String path = fingerprintSpace();
        String ask = path + "/ask";
        LocalDate before = LocalDate.now(SHANGHAI).minusDays(1);
        JsonNode first = run(ask, "{\"question\":\"昨天各机型的指纹解锁成功率是多少？\"}");
        LocalDate after = LocalDate.now(SHANGHAI).minusDays(1);
        String day = first.at("/analysis/context/from").asText();
        // A request can span midnight in Shanghai.
        assertTrue(day.equals(before.toString()) || day.equals(after.toString()), first::toString);
        assertRate(first, 1, day, day, List.of("model"));
        assertTrue(describedTables.contains(FINGERPRINT));
        assertEquals(97.5, first.at("/result/rows/0/1").asDouble());

        String next = followUp("按版本呢？", first);
        JsonNode second = run(ask, next);
        assertRate(second, 2, day, day, List.of("model", "os_build"));
        assertEquals(97.5, second.at("/result/rows/0/2").asDouble());
        assertTrue(second.at("/result/rows/1/2").isNull(), "A zero denominator must not become 0%.");
        assertTrue(request("viewer", "GET", path, null, 200).path("messages").isEmpty());
        assertTrue(request("alice", "GET", path, null, 200).path("messages").isEmpty());

        denyTableAccess = true;
        request("viewer", "POST", ask, next, 403);
        assertEquals(3, checkedSql.size());
        assertEquals(checkedSql.get(1), checkedSql.get(2));
        assertEquals(2, statements.size(), "A prior answer must not authorize the next turn.");
    }

    private void assertRate(JsonNode answer, int turn, String from, String to, List<String> dimensions)
    {
        assertEquals("SUCCEEDED", answer.path("status").asText(), answer::toString);
        JsonNode analysis = answer.path("analysis");
        JsonNode context = analysis.path("context");
        assertEquals(FINGERPRINT, context.path("table").asText());
        assertEquals("fingerprint_rate", context.path("metric").asText());
        assertEquals(from, context.path("from").asText());
        assertEquals(to, context.path("to").asText());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(dimensions), context.path("groupBy"));
        assertEquals("pct", analysis.path("valueColumn").asText());
        assertFalse(analysis.path("formula").asText().isBlank());
        assertEquals("rate-" + turn, analysis.path("queryId").asText());
        assertEquals(turn, statements.size());
        assertEquals(checkedSql, statements);
        assertEquals(answer.path("generatedSql").asText(), statements.getLast());
        String keys = String.join(", ", dimensions);
        String expected = """
                SELECT %s, SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0) AS pct
                FROM %s
                WHERE dt BETWEEN DATE '%s' AND DATE '%s'
                GROUP BY %s
                ORDER BY pct DESC LIMIT 100
                """.formatted(keys, FINGERPRINT, from, to, keys);
        assertEquals(expected.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT),
                statements.getLast().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT));
    }

    @Test
    void deviceMetricsSwitchSourcesAndDimensionsWithoutLosingTheRequestedDates() throws Exception
    {
        String path = shared("/genie/spaces", "genie", """
                {"name":"终端维测","cid":"10","catalog":"datalake","schema":"terminal_ops",
                 "tables":["%s","%s","%s"]}
                """.formatted(FINGERPRINT, ACTIVATIONS, APPS));
        String ask = path + "/ask";
        String question = """
                {"question":"2026-12-07至2026-12-13 OPPO 最新产品的激活量","aggregateOnly":true}
                """;
        request("stranger", "POST", ask, question, 403);
        request("other", "POST", ask, question, 404);
        assertTrue(describedTables.isEmpty());
        assertTrue(checkedSql.isEmpty());
        var activation = run(ask, question);
        assertMetricReceipt(activation, "activations", ACTIVATIONS, "model", "activated", """
                SELECT model, COUNT(DISTINCT device_key) AS activated
                FROM datalake.terminal_ops.device_activation
                WHERE launch_date = (SELECT MAX(launch_date) FROM datalake.terminal_ops.device_activation
                  WHERE LOWER(model) LIKE 'oppo %') AND LOWER(model) LIKE 'oppo %'
                  AND dt BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
                GROUP BY model ORDER BY activated DESC, model LIMIT 100
                """);
        assertEquals("oppo", activation.at("/analysis/context/brand").asText());
        assertEquals(3, activation.at("/result/rowCount").asInt());
        assertEquals("OPPO Find X10", activation.at("/result/rows/0/0").asText());
        assertEquals(34820, activation.at("/result/rows/0/1").asInt());

        var top = run(ask, followUp("2026-12-07至2026-12-13 TOP 应用使用情况", activation));
        assertMetricReceipt(top, "top_apps", APPS, "app", "active", """
                SELECT app, COUNT(DISTINCT device_key) AS active
                FROM datalake.terminal_ops.app_weekly
                WHERE week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
                GROUP BY app ORDER BY active DESC, app LIMIT 5
                """);
        assertFalse(top.at("/analysis/context").has("brand"));
        assertEquals(5, top.at("/result/rowCount").asInt());
        assertEquals("相机", top.at("/result/rows/0/0").asText());
        assertEquals(9632, top.at("/result/rows/0/1").asInt());
        assertEquals("天气", top.at("/result/rows/4/0").asText());

        var apr = run(ask, followUp("同一时间段的 APR 呢？", top));
        String aprSql = """
                SELECT os_build, ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key))
                  / NULLIF(COUNT(DISTINCT device_key), 0), 2) AS affected_pct
                FROM datalake.terminal_ops.app_weekly
                WHERE week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
                GROUP BY os_build ORDER BY os_build LIMIT 100
                """;
        assertMetricReceipt(apr, "apr", APPS, "os_build", "affected_pct", aprSql);
        assertEquals(2, apr.at("/result/rowCount").asInt());
        assertEquals("B.31", apr.at("/result/rows/0/0").asText());
        assertEquals(2.35, apr.at("/result/rows/0/1").asDouble());
        assertEquals(0.89, apr.at("/result/rows/1/1").asDouble());
        for (var answer : List.of(activation, top, apr)) {
            assertEquals("2026-12-07", answer.at("/analysis/context/from").asText());
            assertEquals("2026-12-13", answer.at("/analysis/context/to").asText());
        }

        String follow = followUp("改成2026-12-13", apr);
        var last = run(ask, follow);
        assertMetricReceipt(last, "apr", APPS, "os_build", "affected_pct", aprSql.replace("2026-12-07", "2026-12-13"));
        assertEquals("2026-12-13", last.at("/analysis/context/from").asText());
        assertEquals("2026-12-13", last.at("/analysis/context/to").asText());
        assertEquals(4, statements.size());
        assertTrue(describedTables.containsAll(List.of(ACTIVATIONS, APPS)));
        assertFalse(describedTables.contains(FINGERPRINT));

        denyTableAccess = true;
        var denied = request("viewer", "POST", ask, follow, 403);
        assertFalse(denied.hasNonNull("result"));
        assertEquals(statements.getLast(), checkedSql.getLast());
        assertEquals(5, checkedSql.size());
        assertEquals(4, statements.size());
        assertTrue(request("alice", "GET", path, null, 200).path("messages").isEmpty());
    }

    private void assertMetricReceipt(JsonNode reply, String metric, String source, String group, String value, String expectedSql)
    {
        assertEquals("SUCCEEDED", reply.path("status").asText(), reply::toString);
        assertEquals("SCHEMA_ENGINE", reply.path("engineMode").asText());
        assertEquals("viewer", reply.path("account").asText());
        var analysis = reply.path("analysis");
        assertEquals(metric, analysis.at("/context/metric").asText());
        assertEquals(source, analysis.at("/context/table").asText());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(List.of(group)), analysis.at("/context/groupBy"));
        assertEquals(value, analysis.path("valueColumn").asText());
        assertFalse(analysis.path("formula").asText().isBlank());
        assertEquals("metric-" + statements.size(), analysis.path("queryId").asText());
        assertEquals(group, reply.at("/result/columns/0/name").asText());
        assertEquals(value, reply.at("/result/columns/1/name").asText());
        assertEquals(2, reply.at("/result/columns").size());
        assertEquals(checkedSql, statements);
        assertEquals(reply.path("generatedSql").asText(), statements.getLast());
        assertEquals(expectedSql.strip().replaceAll("\\s+", " "), statements.getLast().strip().replaceAll("\\s+", " "));
    }

    @Test
    void genieClarifiesUnsupportedMetricsAndMissingDatesWithoutCountingOrPreviewingRows() throws Exception
    {
        String ask = fingerprintSpace() + "/ask";
        JsonNode unknown = run(ask, "{\"question\":\"昨天各机型的异常设备占比是多少？\"}");
        JsonNode missingDate = run(ask, "{\"question\":\"各机型的指纹解锁成功率是多少？\"}");
        for (JsonNode reply : List.of(unknown, missingDate)) {
            assertEquals("NEEDS_CLARIFICATION", reply.path("status").asText(), reply::toString);
            assertTrue(reply.path("generatedSql").asText("").isBlank());
            assertFalse(reply.hasNonNull("queryFingerprint"));
            assertFalse(reply.hasNonNull("result"));
            assertFalse(reply.at("/analysis/choices/0/label").asText().isBlank());
            assertFalse(reply.at("/analysis/choices/0/question").asText().isBlank());
        }
        assertTrue(checkedSql.isEmpty());
        assertTrue(statements.isEmpty());

        JsonNode choice = missingDate.at("/analysis/choices/0");
        String question = choice.path("question").asText();
        JsonNode confirmed = run(ask, followUp(question, missingDate));
        String day = confirmed.at("/analysis/context/from").asText();
        assertTrue(question.contains(day));
        assertRate(confirmed, 1, day, day, List.of("model"));
    }

    @Test
    void genieRevalidatesContextInTheDestinationSpaceBeforeQuerying() throws Exception
    {
        String ask = fingerprintSpace() + "/ask";
        String other = shared("/genie/spaces", "genie", """
                {"name":"授权范围不同","cid":"10","catalog":"archive","schema":"terminal_ops",
                 "tables":["archive.terminal_ops.fold_fingerprint"]}
                """) + "/ask";
        String question = WorkspaceJson.write(Map.of("question", "按版本呢？", "context", Map.of(
                "table", FINGERPRINT, "metric", "fingerprint_rate", "from", "2026-12-07", "to", "2026-12-13",
                "groupBy", List.of("model"))));
        request("stranger", "POST", ask, question, 403);
        JsonNode missing = request("other", "POST", ask, question, 404);
        assertEquals("专家不存在或不属于当前租户", missing.path("message").asText());
        JsonNode forbidden = request("viewer", "POST", other, question, 403);
        assertEquals("GENIE_TABLE_FORBIDDEN", forbidden.path("code").asText());
        assertEquals("无法从当前专家绑定的数据表中唯一确定该表，请重新选择", forbidden.path("message").asText());
        assertFalse(describedTables.contains(FINGERPRINT));
        for (String invalid : List.of(
                question.replace("2026-12-07", "2026-12-32"),
                question.replace("2026-12-07", "2026-12-14"),
                question.replace("model", "model, private_column"))) {
            JsonNode rejected = request("viewer", "POST", ask, invalid, 400);
            assertEquals("INVALID_GENIE_CONTEXT", rejected.path("code").asText());
        }
        assertTrue(checkedSql.isEmpty());
        assertTrue(statements.isEmpty());
        assertRate(run(ask, question), 1, "2026-12-07", "2026-12-13", List.of("model", "os_build"));
    }

    @Test
    void savingAnAggregateFollowUpCreatesOnePrivateWorkspaceQueryWithoutRerunningIt() throws Exception
    {
        String space = fingerprintSpace();
        var first = run(space + "/ask", "{\"question\":\"2026-12-13 指纹解锁率是多少？\"}");
        var answer = run(space + "/ask", followUp("按版本呢？", first));
        var body = saveRequest(answer);
        body.set("context", first.at("/analysis/context"));
        String path = space + "/queries";
        String sql = answer.path("generatedSql").asText();
        assertTrue(sql.contains("os_build"));
        var created = request("viewer", "POST", path, body.toString(), 201);
        String id = created.path("id").asText();
        assertFalse(id.isBlank());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("id", id, "owner", "viewer",
                "name", "指纹解锁率", "created", true)), created);
        var replay = run(path, body.toString());
        assertEquals(((ObjectNode) created).deepCopy().put("created", false), replay);
        assertEquals(List.of(first.path("generatedSql").asText(), sql, sql, sql), checkedSql);
        assertEquals(2, statements.size(), "Saving and replaying must authorize the aggregate without executing it.");
        var conflict = request("viewer", "POST", path, body.deepCopy().put("name", "另一份查询").toString(), 409);
        assertEquals("REQUEST_ID_CONFLICT", conflict.path("code").asText());

        var saved = request("viewer", "GET", "/queries/" + id, null, 200);
        assertEquals("viewer", saved.path("owner").asText());
        assertEquals("sales", saved.path("tenantId").asText());
        assertEquals("workspace", saved.path("source").asText());
        assertEquals("指纹解锁率", saved.path("name").asText());
        assertEquals("10", saved.path("cid").asText());
        assertEquals("datalake", saved.path("catalog").asText());
        assertEquals("terminal_ops", saved.path("schema").asText());
        assertEquals("TRINO", saved.path("engine").asText());
        assertEquals(sql, saved.path("sql").asText());
        assertEquals(1, saved.path("versions").size());
        assertEquals(1, saved.at("/versions/0/version").asInt());
        assertEquals("viewer", saved.at("/versions/0/author").asText());
        assertEquals(sql, saved.at("/versions/0/sql").asText());
        assertFalse(saved.toString().contains("97.5"));
        var list = request("viewer", "GET", "/queries", null, 200).path("queries");
        assertEquals(1, list.size());
        assertEquals(saved, list.get(0));
        var summaries = new WorkspaceStore(db).listQuerySummaries("sales", "viewer", false);
        assertEquals(1, summaries.size());
        assertEquals(id, summaries.getFirst().get("id"));
        assertEquals("workspace", summaries.getFirst().get("source"));
        for (String actor : List.of("alice", "stranger", "other")) {
            assertTrue(request(actor, "GET", "/queries", null, 200).path("queries").isEmpty());
            request(actor, "GET", "/queries/" + id, null, actor.equals("other") ? 404 : 403);
        }
        var audit = db.withHandle(h -> h.createQuery("""
                        SELECT detail_json FROM ws_audit_log WHERE tenant='sales' AND account='viewer'
                        AND action='QUERY_CREATE' AND resource_kind='query' AND resource_id=:id
                        """).bind("id", id).mapTo(String.class).one());
        assertEquals("genie", WorkspaceJson.tryParse(audit).path("source").asText());
        assertFalse(audit.contains("SELECT") || audit.contains("按版本") || audit.contains("97.5"));
        assertTrue(request("alice", "GET", space, null, 200).path("messages").isEmpty());

        request("viewer", "PUT", "/queries/" + id, "{\"sql\":\"SELECT 12\"}", 200);
        var changed = request("viewer", "POST", path, body.toString(), 409);
        assertEquals("GENIE_QUERY_CHANGED", changed.path("code").asText());
        assertEquals("SELECT 12", request("viewer", "GET", "/queries/" + id, null, 200).path("sql").asText());
        assertEquals(2, statements.size());
    }

    private static ObjectNode saveRequest(JsonNode answer)
    {
        assertEquals("SUCCEEDED", answer.path("status").asText(), answer::toString);
        assertEquals("SCHEMA_ENGINE", answer.path("engineMode").asText());
        String fingerprint = answer.path("queryFingerprint").asText();
        assertTrue(fingerprint.matches("[a-f0-9]{64}"));
        return WorkspaceJson.MAPPER.createObjectNode().put("expectedAccount", "viewer")
                .put("expectedTenantId", "sales").put("name", "  指纹解锁率  ")
                .put("question", answer.path("question").asText()).put("queryFingerprint", fingerprint)
                .put("requestKey", UUID.randomUUID().toString());
    }

    @Test
    void concurrentFirstSavesShareTheSameQueryAndAuditEntry() throws Exception
    {
        String space = fingerprintSpace();
        var body = saveRequest(run(space + "/ask", "{\"question\":\"2026-12-13 指纹解锁率是多少？\"}"));
        body.put("name", " 名" + "称".repeat(99) + " ");
        var save = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1" + space + "/queries"))
                .header("Content-Type", "application/json")
                .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + viewer)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var first = http.sendAsync(save, HttpResponse.BodyHandlers.ofString());
        var second = http.sendAsync(save, HttpResponse.BodyHandlers.ofString());
        var replies = List.of(first.join(), second.join());
        assertEquals(List.of(200, 201), replies.stream().map(HttpResponse::statusCode).sorted().toList());
        var queries = request("viewer", "GET", "/queries", null, 200).path("queries");
        assertEquals(1, queries.size());
        assertEquals(1, queries.at("/0/versions").size());
        for (var reply : replies) {
            var receipt = WorkspaceJson.tryParse(reply.body());
            assertEquals(queries.at("/0/id"), receipt.get("id"));
            assertEquals(reply.statusCode() == 201, receipt.path("created").asBoolean());
        }
        var creates = db.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM ws_audit_log WHERE action='QUERY_CREATE'")
                .mapTo(Integer.class).one());
        assertEquals(1, creates);
        assertEquals(1, statements.size());
    }

    @Test
    void nonTrinoSpacesCannotIssueOrReuseSavedQueryReceipts() throws Exception
    {
        String space = fingerprintSpace();
        String question = "{\"question\":\"2026-12-13 指纹解锁率是多少？\"}";
        var answer = run(space + "/ask", question);
        var body = saveRequest(answer);
        db.useHandle(h -> h.execute("UPDATE ws_genie_space SET engine='SPARK' WHERE id=?", answer.path("spaceId").asText()));
        var stale = request("viewer", "POST", space + "/queries", body.toString(), 409);
        assertEquals("GENIE_QUERY_CHANGED", stale.path("code").asText());
        var incompatible = request("viewer", "POST", space + "/ask", question, 400);
        assertEquals("UNSUPPORTED_ENGINE", incompatible.path("code").asText());
        assertFalse(incompatible.hasNonNull("queryFingerprint"));
        assertTrue(request("viewer", "GET", "/queries", null, 200).path("queries").isEmpty());
        assertEquals(1, statements.size());
    }

    @Test
    void mixedDashboardSkipsSparkBeforeAuthorizationAndStillRefreshesTrino() throws Exception
    {
        String id = (String) new WorkspaceStore(db).createQuery("sales", "alice", "spark", "", "SELECT 61",
                null, "10", "sales", "daily", "SPARK", List.of()).get("id");
        request("alice", "PUT", "/acl/query/" + id, GRANT, 200);
        String path = shared("/dashboards", "dashboard", """
                {"name":"mixed","widgets":[{"queryId":"%s","cid":"10"},{"cid":"10","sql":"SELECT 62"}]}
                """.formatted(id));
        var widgets = run(path + "/refresh", "{}").path("widgets");
        assertTrue(widgets.at("/0/lastError").asText().contains("Trino"), widgets::toString);
        assertFalse(widgets.get(0).hasNonNull("lastResult"));
        assertEquals(VALUE, widgets.at("/1/lastResult/rows/0/0").asInt());
        assertEquals(1, checkedSql.size());
        assertEquals(1, statements.size());
    }

    @Test
    void savingRequiresTheOriginalSessionAndRejectsClientSqlOrInvalidReceipts() throws Exception
    {
        String space = fingerprintSpace();
        String path = space + "/queries";
        var body = saveRequest(run(space + "/ask", "{\"question\":\"2026-12-13 指纹解锁率是多少？\"}"));
        for (String actor : List.of("alice", "other")) {
            var switched = request(actor, "POST", path, body.toString(), 403);
            assertEquals("GENIE_QUERY_IDENTITY_CHANGED", switched.path("code").asText());
        }
        var tenant = request("viewer", "POST", path, body.deepCopy().put("expectedTenantId", "hr").toString(), 403);
        assertEquals("GENIE_QUERY_IDENTITY_CHANGED", tenant.path("code").asText());
        request("stranger", "POST", path, body.deepCopy().put("expectedAccount", "stranger").toString(), 403);
        request("other", "POST", path,
                body.deepCopy().put("expectedAccount", "other").put("expectedTenantId", "hr").toString(), 404);

        for (String field : List.of("expectedAccount", "expectedTenantId", "question", "name", "requestKey", "queryFingerprint")) {
            request("viewer", "POST", path, body.deepCopy().without(field).toString(), 400);
            request("viewer", "POST", path, body.deepCopy().put(field, 1).toString(), 400);
        }
        for (String field : List.of("sql", "generatedSql", "result", "owner", "catalog", "cid", "engine", "aiEndpointId", "aggregateOnly")) {
            var rejected = request("viewer", "POST", path, body.deepCopy().put(field, "SELECT 123").toString(), 400);
            assertEquals("INVALID_GENIE_QUERY", rejected.path("code").asText());
        }
        for (String invalid : List.of(" ", "指纹\n解锁率", "名".repeat(101))) {
            request("viewer", "POST", path, body.deepCopy().put("name", invalid).toString(), 400);
        }
        for (String invalid : List.of("not-a-key", "11111111-1111-1111-8111-111111111111", "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA")) {
            request("viewer", "POST", path, body.deepCopy().put("requestKey", invalid).toString(), 400);
        }
        for (String invalid : List.of("a".repeat(63), "A".repeat(64), "z".repeat(64))) {
            request("viewer", "POST", path, body.deepCopy().put("queryFingerprint", invalid).toString(), 400);
        }
        request("viewer", "POST", path, body.deepCopy().putNull("context").toString(), 400);
        request("viewer", "POST", path, "{\"name\":\"duplicate\"," + body.toString().substring(1), 400);
        request("viewer", "POST", path, body + " {}", 400);
        var injected = body.deepCopy();
        injected.putObject("context").put("table", FINGERPRINT).put("sql", "SELECT 123");
        var rejected = request("viewer", "POST", path, injected.toString(), 400);
        assertEquals("INVALID_GENIE_CONTEXT", rejected.path("code").asText());
        assertEquals(1, describedTables.size());
        assertEquals(1, checkedSql.size());
        assertEquals(1, statements.size());
        assertTrue(request("viewer", "GET", "/queries", null, 200).path("queries").isEmpty());
    }

    @Test
    void savingRebuildsTheSamePlanAndRequiresFreshSchemaAndPermissionsEvenForRetries() throws Exception
    {
        String space = fingerprintSpace();
        String path = space + "/queries";
        var first = run(space + "/ask", "{\"question\":\"2026-12-13 指纹解锁率是多少？\"}");
        var answer = run(space + "/ask", followUp("按版本呢？", first));
        var body = saveRequest(answer);
        body.set("context", first.at("/analysis/context"));
        var changedDates = body.deepCopy();
        ((ObjectNode) changedDates.get("context")).put("from", "2026-12-12");
        for (String changed : List.of(changedDates.toString(),
                body.deepCopy().put("queryFingerprint", first.path("queryFingerprint").asText()).toString(),
                body.deepCopy().put("question", "SELECT attempts FROM " + FINGERPRINT).toString())) {
            var rejected = request("viewer", "POST", path, changed, 409);
            assertEquals("GENIE_QUERY_CHANGED", rejected.path("code").asText());
        }
        var other = request("viewer", "POST", fingerprintSpace() + "/queries", body.toString(), 409);
        assertEquals("GENIE_QUERY_CHANGED", other.path("code").asText());
        String id = first.path("spaceId").asText();
        db.useHandle(h -> h.execute("UPDATE ws_genie_space SET cid='11' WHERE id=?", id));
        var moved = request("viewer", "POST", path, body.toString(), 409);
        assertEquals("GENIE_QUERY_CHANGED", moved.path("code").asText());
        db.useHandle(h -> h.execute("UPDATE ws_genie_space SET cid='10' WHERE id=?", id));
        // A normal interactive DESCRIBE just cached the old field. Saving must consult the gateway again.
        int before = describedTables.size();
        renameSuccesses = true;
        var schemaChanged = request("viewer", "POST", path, body.toString(), 409);
        assertEquals("GENIE_QUERY_CHANGED", schemaChanged.path("code").asText());
        assertEquals(before + 1, describedTables.size());
        assertEquals(2, checkedSql.size());
        renameSuccesses = false;
        denyTableAccess = true;
        request("viewer", "POST", path, body.toString(), 403);
        assertEquals(3, checkedSql.size());
        assertTrue(request("viewer", "GET", "/queries", null, 200).path("queries").isEmpty());
        denyTableAccess = false;
        request("viewer", "POST", path, body.toString(), 201);
        denyTableAccess = true;
        request("viewer", "POST", path, body.toString(), 403);
        assertEquals(5, checkedSql.size());
        assertEquals(answer.path("generatedSql").asText(), checkedSql.getLast());
        denyTableAccess = false;
        request("alice", "PUT", "/acl/genie/" + id, GRANT.replace("viewer", "stranger"), 200);
        request("viewer", "POST", path, body.toString(), 403);
        request("viewer", "POST", path, body.deepCopy().put("requestKey", UUID.randomUUID().toString()).toString(), 403);
        assertEquals(5, checkedSql.size());
        assertEquals(2, statements.size());
        assertEquals(1, request("viewer", "GET", "/queries", null, 200).path("queries").size());
    }

    @Test
    void benchmarkUsesOnlyViewerAggregatesAndRechecksEachTurn() throws Exception
    {
        String space = shared("/genie/spaces", "genie", """
                {"name":"指纹评测","cid":"10","tables":["datalake.terminal_ops.fold_fingerprint"],
                 "aiEndpointId":"offline-endpoint"}
                """);
        String benchmark = space + "/benchmark";
        var body = WorkspaceJson.MAPPER.createObjectNode().put("expectedAccount", "viewer")
                .put("expectedTenantId", "sales").put("question", "统计每日尝试次数中位数");
        var clarification = run(benchmark, body.toString());
        assertEquals("NEEDS_CLARIFICATION", clarification.path("status").asText(), clarification::toString);
        assertEquals("SCHEMA_ENGINE", clarification.path("engineMode").asText());
        assertFalse(clarification.hasNonNull("result"));
        assertTrue(describedTables.isEmpty());
        assertTrue(checkedSql.isEmpty());

        var first = run(benchmark, body.put("question", "2026-12-13 指纹解锁率是多少？").toString());
        assertRate(first, 1, "2026-12-13", "2026-12-13", List.of("model"));
        assertEquals("viewer", first.path("account").asText());
        assertEquals(space, "/genie/spaces/" + first.path("spaceId").asText());
        assertEquals("SCHEMA_ENGINE", first.path("engineMode").asText());
        assertEquals(97.5, first.at("/result/rows/0/1").asDouble());
        body.put("question", "按版本呢？").set("context", first.at("/analysis/context"));
        var second = run(benchmark, body.toString());
        assertRate(second, 2, "2026-12-13", "2026-12-13", List.of("model", "os_build"));
        assertTrue(second.at("/result/rows/1/2").isNull());
        assertTrue(request("alice", "GET", space, null, 200).path("messages").isEmpty());

        denyTableAccess = true;
        var denied = request("viewer", "POST", benchmark, body.toString(), 403);
        assertFalse(denied.hasNonNull("result"));
        assertEquals(3, checkedSql.size());
        assertEquals(second.path("generatedSql").asText(), checkedSql.getLast());
        assertEquals(2, statements.size());
        denyTableAccess = false;
        String acl = "/acl/genie/" + first.path("spaceId").asText();
        request("alice", "PUT", acl, GRANT.replace("viewer", "stranger"), 200);
        request("viewer", "POST", benchmark, body.toString(), 403);
        assertEquals(3, checkedSql.size());
        assertEquals(2, statements.size());

        // The shared resource ACL defaults to same-tenant viewer when all entries are removed.
        request("alice", "PUT", acl, "{\"entries\":[]}", 200);
        run(benchmark, body.toString());
        assertEquals(4, checkedSql.size());
        assertEquals(3, statements.size());
    }

    @Test
    void benchmarkRejectsIdentityChangesAndUntrustedFieldsBeforeQuerying() throws Exception
    {
        String path = fingerprintSpace() + "/benchmark";
        var body = WorkspaceJson.MAPPER.createObjectNode().put("question", "2026-12-13 指纹解锁率是多少？")
                .put("expectedAccount", "viewer").put("expectedTenantId", "sales");
        var anonymous = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1" + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{")).build();
        assertEquals(401, http.send(anonymous, HttpResponse.BodyHandlers.ofString()).statusCode());
        for (String actor : List.of("alice", "other")) {
            var changed = request(actor, "POST", path, body.toString(), 403);
            assertEquals("GENIE_BENCHMARK_IDENTITY_CHANGED", changed.path("code").asText());
        }
        var tenant = request("viewer", "POST", path, body.deepCopy().put("expectedTenantId", "hr").toString(), 403);
        assertEquals("GENIE_BENCHMARK_IDENTITY_CHANGED", tenant.path("code").asText());
        request("stranger", "POST", path, body.deepCopy().put("expectedAccount", "stranger").toString(), 403);
        request("other", "POST", path,
                body.deepCopy().put("expectedAccount", "other").put("expectedTenantId", "hr").toString(), 404);

        for (String field : List.of("question", "expectedAccount", "expectedTenantId")) {
            request("viewer", "POST", path, body.deepCopy().without(field).toString(), 400);
            request("viewer", "POST", path, body.deepCopy().put(field, 1).toString(), 400);
        }
        for (String field : List.of("sql", "queryId", "spaceId", "account", "tenantId", "aiEndpointId", "cid", "bypassCache")) {
            request("viewer", "POST", path, body.deepCopy().put(field, "SELECT 123").toString(), 400);
        }
        request("viewer", "POST", path, body.deepCopy().put("aggregateOnly", false).toString(), 400);
        request("viewer", "POST", path, body.deepCopy().putNull("context").toString(), 400);
        request("viewer", "POST", path, "{\"expectedAccount\":\"alice\"," + body.toString().substring(1), 400);
        request("viewer", "POST", path, body + " {}", 400);
        var pastedSql = run(path, body.deepCopy().put("question", "SELECT attempts FROM " + FINGERPRINT).toString());
        assertEquals("NEEDS_CLARIFICATION", pastedSql.path("status").asText());
        assertTrue(pastedSql.path("generatedSql").asText("").isBlank());
        var context = body.putObject("context").put("metric", "fingerprint_rate").put("table", FINGERPRINT);
        context.put("sql", "SELECT 123");
        request("viewer", "POST", path, body.toString(), 400);
        context.remove("sql");
        context.putArray("groupBy").add("model, secret_column");
        request("viewer", "POST", path, body.toString(), 400);
        context.putArray("groupBy").add("model");
        String another = shared("/genie/spaces", "genie", """
                {"name":"独立评测","cid":"10","tables":["archive.terminal_ops.fold_fingerprint"]}
                """);
        var outside = request("viewer", "POST", another + "/benchmark", body.toString(), 403);
        assertEquals("GENIE_TABLE_FORBIDDEN", outside.path("code").asText());
        assertTrue(describedTables.isEmpty());
        assertTrue(checkedSql.isEmpty());
        assertTrue(statements.isEmpty());
    }

    @Test
    @Tag("result-cache")
    void benchmarkAlwaysExecutesTheSameSqlEvenWithAWarmInteractiveCache() throws Exception
    {
        // A per-test data source keeps this live Redis entry separate from every other test run.
        String space = shared("/genie/spaces", "genie", """
                {"name":"结果缓存验证","cid":"%s","tables":["%s"]}
                """.formatted(schema, FINGERPRINT));
        String question = "2026-12-13 指纹解锁率是多少？";
        String interactive = WorkspaceJson.write(Map.of("question", question));
        var first = run(space + "/ask", interactive);
        assertRate(first, 1, "2026-12-13", "2026-12-13", List.of("model"));
        // Cache publication follows query completion. Establish an actual hit before testing bypass.
        boolean warm = false;
        for (int attempt = 0; !warm && attempt < 5; attempt++) {
            int before = statements.size();
            var answer = run(space + "/ask", interactive);
            assertEquals("SUCCEEDED", answer.path("status").asText());
            warm = statements.size() == before;
        }
        assertTrue(warm, "Interactive query never hit Redis");
        int before = statements.size();
        String body = WorkspaceJson.write(Map.of("question", question, "expectedAccount", "viewer", "expectedTenantId", "sales"));
        for (int i = 1; i <= 2; i++) {
            var answer = run(space + "/benchmark", body);
            assertEquals(first.path("generatedSql"), answer.path("generatedSql"));
            assertEquals(first.at("/result/rows"), answer.at("/result/rows"));
            assertEquals(before + i, statements.size());
            assertEquals("rate-" + (before + i), answer.at("/analysis/queryId").asText());
            assertEquals(checkedSql.getLast(), statements.getLast());
        }
    }

    @Test
    void nativeAggregateOnlyBypassesConfiguredModelBeforeAnyQuery() throws Exception
    {
        String path = shared("/genie/spaces", "genie", """
                {"name":"终端问数","cid":"10","tables":["datalake.terminal_ops.fold_fingerprint"],"aiEndpointId":"offline-endpoint"}
                """) + "/ask";
        JsonNode clarification = run(path, """
                {"question":"统计每日尝试次数中位数","aggregateOnly":true}
                """);
        assertEquals("NEEDS_CLARIFICATION", clarification.path("status").asText(), clarification::toString);
        assertEquals("SCHEMA_ENGINE", clarification.path("engineMode").asText());
        assertFalse(clarification.hasNonNull("result"));
        request("viewer", "POST", path, """
                {"question":"统计每日尝试次数中位数","aggregateOnly":"true"}
                """, 400);
        assertTrue(checkedSql.isEmpty());
        assertTrue(statements.isEmpty());
        JsonNode answer = run(path, """
                {"question":"2026-12-13 指纹解锁率是多少？","aggregateOnly":true}
                """);
        assertRate(answer, 1, "2026-12-13", "2026-12-13", List.of("model"));
        assertEquals("SCHEMA_ENGINE", answer.path("engineMode").asText());
    }

    @Test
    void aiEndpointLifecycleProbesOnlyTheLocalModelFixture() throws Exception
    {
        var calls = new CopyOnWriteArrayList<String>();
        upstream.createContext("/fixture/v1/models", ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            boolean authorized = "Bearer test-owner-only".equals(ex.getRequestHeaders().getFirst("Authorization"));
            reply(ex, authorized ? 200 : 401, Map.of("data", List.of(Map.of("id", "model-b"))));
        });
        String endpoints = "/ai/endpoints";
        String body = WorkspaceJson.write(Map.of("name", "Fixture", "modelName", "model-a",
                "baseUrl", "http://127.0.0.1:" + upstream.getAddress().getPort() + "/fixture/v1/",
                "apiKey", "test-owner-only"));
        assertEquals("SSRF_BLOCKED", request("alice", "POST", endpoints, body, 400).path("code").asText());
        OutboundUrlGuard.configureAllowlist(Set.of("127.0.0.1"));
        try {
            var created = request("alice", "POST", endpoints, body, 201);
            assertEquals("alice", created.path("owner").asText());
            assertTrue(created.path("hasApiKey").asBoolean());
            assertEquals("test...only", created.path("apiKeyHint").asText());
            assertFalse(created.toString().contains("test-owner-only"));
            String path = endpoints + "/" + created.get("id").asText();
            String update = WorkspaceJson.write(Map.of("modelName", "model-b", "rateLimitRpm", 42));
            request("viewer", "PUT", path, update, 403);
            request("other", "POST", path + "/probe", "{}", 404);
            assertTrue(calls.isEmpty());

            var updated = request("alice", "PUT", path, update, 200);
            assertEquals("model-b", updated.path("modelName").asText());
            assertEquals(42, updated.path("rateLimitRpm").asInt());
            assertFalse(updated.toString().contains("test-owner-only"));
            var probe = request("alice", "POST", path + "/probe", "{}", 200);
            assertEquals("HEALTHY", probe.path("status").asText());
            assertEquals(200, probe.path("httpStatus").asInt());
            var listed = request("alice", "GET", endpoints, null, 200).at("/endpoints/0");
            assertEquals(created.get("id"), listed.get("id"));
            assertEquals("HEALTHY", listed.path("lastProbeStatus").asText());
            assertTrue(listed.hasNonNull("lastProbeAt"));
            assertFalse(listed.toString().contains("test-owner-only"));

            request("viewer", "DELETE", path, null, 403);
            request("alice", "DELETE", path, null, 204);
            assertTrue(request("alice", "GET", endpoints, null, 200).path("endpoints").isEmpty());
            request("alice", "POST", path + "/probe", "{}", 404);
            assertEquals(List.of("GET /fixture/v1/models"), calls);
        }
        finally {
            OutboundUrlGuard.configureAllowlist(Set.of());
        }
    }

    @Test
    void genieUnavailableConfiguredModelCannotSilentlyRunAnotherQuery() throws Exception
    {
        // This fixture has no AI gateway. An open question must not silently turn into a sample query.
        String path = shared("/genie/spaces", "genie", """
                {"name":"独立分析","cid":"10","tables":["sales.daily.orders"],"aiEndpointId":"offline-endpoint"}
                """);
        JsonNode reply = run(path + "/ask", "{\"question\":\"统计 orders 的金额中位数\"}");
        assertEquals("FAILED", reply.path("status").asText(), reply::toString);
        assertFalse(reply.hasNonNull("queryFingerprint"));
        assertFalse(reply.hasNonNull("result"));
        assertTrue(checkedSql.isEmpty());
        assertTrue(statements.isEmpty());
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
        assertTrue(checkedSql.isEmpty());
    }

    private JsonNode run(String path, String body) throws Exception
    {
        return request("viewer", "POST", path, body, 200);
    }

    private JsonNode request(String user, String method, String path, String body, int expected) throws Exception
    {
        Instant now = Instant.now();
        String cookie = user.equals("viewer") ? viewer :
                auth.encodeCookie(new WorkspaceAuth.SessionCookie(user, "sid-" + user, now, now.plusSeconds(120)));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1" + path))
                .header("Content-Type", "application/json")
                .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + cookie)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String context = user + " " + method + " " + path;
        assertEquals(expected, response.statusCode(), () -> context + " " + response.body());
        if (path.endsWith("/benchmark") && expected == 200 || path.startsWith("/genie/spaces/") && path.endsWith("/queries") && expected < 300) {
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        }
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
