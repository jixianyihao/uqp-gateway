package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceApp;
import io.uqp.workspace.WorkspaceConfig;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Airflow 3.4.1 unified self-hosted integration:
 * external DAG discovery/tasks/trigger/pause/redacted logs, per-job hosted trigger fallback,
 * native {@code /api/v2/backfills} lifecycle & controls, {@code backfill__} run validation,
 * and tenant-admin RBAC enforcement on external DAG discovery.
 */
class Airflow3UnifiedIntegrationTest
{
    private static final String HOSTED_DAG = "uqp_" + "a".repeat(32);
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile boolean hostedDagExists = true;
    private volatile boolean backfillPaused = false;
    private volatile boolean backfillCancelled = false;
    private HttpServer upstream;
    private Javalin app;
    private AirflowClient airflow;
    private WorkspaceAuth auth;

    @BeforeEach
    void setUp(@TempDir Path temp) throws Exception
    {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String path = ex.getRequestURI().getPath();
            String user = path.substring(path.lastIndexOf('/') + 1);
            reply(ex, 200, WorkspaceJson.write(Map.of(
                    "account", user, "tenant", "sales",
                    "adminTenants", "lead".equals(user) ? List.of("sales") : List.of(),
                    "platformAdmin", "ops".equals(user))));
        });
        upstream.createContext("/auth/token", ex -> reply(ex, 201, "{\"access_token\":\"af3-token\"}"));
        upstream.createContext("/api/v2/backfills", ex -> {
            if (!"Bearer af3-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            calls.add(method + " " + ex.getRequestURI());
            if ("POST".equals(method) && "/api/v2/backfills".equals(path)) {
                JsonNode req = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(ex, 200, WorkspaceJson.write(Map.of(
                        "id", 42,
                        "dag_id", req.path("dag_id").asText(),
                        "from_date", req.path("from_date").asText(),
                        "to_date", req.path("to_date").asText(),
                        "reprocess_behavior", req.path("reprocess_behavior").asText(),
                        "max_active_runs", req.path("max_active_runs").asInt(1),
                        "run_backwards", req.path("run_backwards").asBoolean(false),
                        "is_paused", false,
                        "created_at", "2026-12-28T00:00:00Z",
                        "updated_at", "2026-12-28T00:00:00Z")));
            }
            else if ("PUT".equals(method) && path.equals("/api/v2/backfills/42/pause")) {
                backfillPaused = true;
                reply(ex, 200, backfillPayload(42, true, null));
            }
            else if ("PUT".equals(method) && path.equals("/api/v2/backfills/42/unpause")) {
                backfillPaused = false;
                reply(ex, 200, backfillPayload(42, false, null));
            }
            else if ("PUT".equals(method) && path.equals("/api/v2/backfills/42/cancel")) {
                backfillCancelled = true;
                reply(ex, 200, backfillPayload(42, false, "2026-12-28T00:05:00Z"));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/backfills/42")) {
                reply(ex, 200, backfillPayload(42, backfillPaused, backfillCancelled ? "2026-12-28T00:05:00Z" : null));
            }
            else {
                reply(ex, 200, WorkspaceJson.write(Map.of("backfills", List.of(
                        WorkspaceJson.tryParse(backfillPayload(42, backfillPaused, null))))));
            }
        });
        upstream.createContext("/api/v2/dags", ex -> {
            if (!"Bearer af3-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            calls.add(method + " " + ex.getRequestURI());
            if ("GET".equals(method) && "/api/v2/dags".equals(path)) {
                reply(ex, 200, WorkspaceJson.write(Map.of("dags", List.of(
                        Map.of("dag_id", "uqp_workspace_runner", "is_paused", false, "is_stale", false, "has_import_errors", false),
                        Map.of("dag_id", HOSTED_DAG, "is_paused", false, "is_stale", false, "has_import_errors", false),
                        Map.ofEntries(
                                Map.entry("dag_id", "corp_sales_dbt"),
                                Map.entry("dag_display_name", "Sales DBT Daily"),
                                Map.entry("description", "Daily sales mart"),
                                Map.entry("is_paused", false),
                                Map.entry("is_stale", false),
                                Map.entry("has_import_errors", false),
                                Map.entry("scheduling_state", "active"),
                                Map.entry("timetable_summary", "0 3 * * *"),
                                Map.entry("max_active_runs", 2),
                                Map.entry("tags", List.of(Map.of("name", "sales"))),
                                Map.entry("owners", List.of("data-eng")))))));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt")) {
                reply(ex, 200, WorkspaceJson.write(Map.of(
                        "dag_id", "corp_sales_dbt", "description", "Daily sales mart",
                        "is_paused", false, "is_stale", false, "has_import_errors", false,
                        "scheduling_state", "active", "timetable_summary", "0 3 * * *", "max_active_runs", 2,
                        "tags", List.of(Map.of("name", "sales")))));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt/tasks")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("tasks", List.of(
                        Map.of("task_id", "extract_ods", "operator_name", "PythonOperator",
                                "downstream_task_ids", List.of("build_dwd")),
                        Map.of("task_id", "build_dwd", "operator_name", "SparkKubernetesOperator",
                                "downstream_task_ids", List.of(),
                                "outlets", List.of(Map.of("uri", "uqp://sales/table/iceberg.dwd.sales_daily")))))));
            }
            else if ("POST".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt/dagRuns")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "corp_sales_dbt", "dag_run_id", "uqp_run-ext1", "state", "queued")));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt/dagRuns/uqp_run-ext1")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "corp_sales_dbt", "dag_run_id", "uqp_run-ext1", "state", "success")));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt/dagRuns/uqp_run-ext1/taskInstances")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("task_instances", List.of(
                        Map.of("dag_id", "corp_sales_dbt", "dag_run_id", "uqp_run-ext1",
                                "task_id", "build_dwd", "state", "success", "try_number", 1, "map_index", -1, "duration", 12.5)))));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt/dagRuns/uqp_run-ext1/taskInstances/build_dwd/logs/1")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("content", List.of(
                        Map.of("event", "Started job Authorization: Bearer secret-token-1234567890"),
                        Map.of("event", "Rows written: 1200")))));
            }
            else if ("PATCH".equals(method) && path.equals("/api/v2/dags/corp_sales_dbt")) {
                JsonNode req = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "corp_sales_dbt", "is_paused", req.path("is_paused").asBoolean())));
            }
            else if ("GET".equals(method) && path.equals("/api/v2/dags/" + HOSTED_DAG)) {
                if (!hostedDagExists) {
                    reply(ex, 404, "{\"detail\":\"not found\"}");
                }
                else {
                    reply(ex, 200, WorkspaceJson.write(Map.of(
                            "dag_id", HOSTED_DAG, "is_paused", false, "is_stale", false,
                            "has_import_errors", false, "scheduling_state", "active")));
                }
            }
            else if ("POST".equals(method) && path.equals("/api/v2/dags/" + HOSTED_DAG + "/dagRuns")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", HOSTED_DAG, "dag_run_id", "uqp_run-perjob1", "state", "queued")));
            }
            else {
                reply(ex, 404, "{\"detail\":\"unknown\"}");
            }
        });
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        var console = new ConsoleInternalClient(url, Files.writeString(temp.resolve("token"), "fixture"), http);
        auth = new WorkspaceAuth(new byte[32], null, null, console, url, "", http, Clock.systemUTC());
        airflow = new AirflowClient(new WorkspaceConfig.AirflowConfig(url, "runner", "fixture", "uqp_workspace_runner", "https://airflow.corp", true), http);
        var service = new EngineeringService(null, null, auth, null, airflow, null, null);
        app = WorkspaceApp.createServer(auth, null, null, console, null, null, null, "", "",
                List.of(new EngineeringRoutes(auth, null, service)::register), null).start("127.0.0.1", 0);
    }

    @AfterEach
    void tearDown()
    {
        if (app != null) app.stop();
        if (upstream != null) upstream.stop(0);
        http.close();
    }

    @Test
    void discoversExternalDagsFiltersInternalAndParsesTaskGraphWithOutlets()
    {
        List<Map<String, Object>> dags = airflow.listExternalDags("", 50);
        assertEquals(1, dags.size());
        assertEquals("corp_sales_dbt", dags.getFirst().get("dagId"));

        Map<String, Object> detail = airflow.getExternalDagDetail("corp_sales_dbt");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) detail.get("tasks");
        assertEquals(2, tasks.size());
        assertEquals("build_dwd", tasks.get(1).get("taskKey"));
        assertEquals(List.of("extract_ods"), tasks.get(1).get("dependsOn"));
        assertEquals(List.of("uqp://sales/table/iceberg.dwd.sales_daily"), tasks.get(1).get("outlets"));

        // Internal UQP DAGs cannot be accessed through external DAG methods
        assertThrows(WorkspaceApiException.class, () -> airflow.getExternalDagDetail(HOSTED_DAG));
        assertThrows(WorkspaceApiException.class, () -> airflow.getExternalDagDetail("uqp_workspace_runner"));
    }

    @Test
    void triggersExternalDagRedactsLogsAndTogglesPause()
    {
        Map<String, Object> run = airflow.triggerExternalDagRun("corp_sales_dbt", "uqp_run-ext1", null, Map.of("k", "v"));
        assertEquals("queued", run.get("state"));

        Map<String, Object> logs = airflow.getAnyDagRunLogs("run-ext1", "corp_sales_dbt", "uqp_run-ext1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tis = (List<Map<String, Object>>) logs.get("taskInstances");
        assertEquals(1, tis.size());
        String logText = String.valueOf(tis.getFirst().get("log"));
        assertFalse(logText.contains("secret-token-1234567890"), "Bearer token must be redacted: " + logText);
        assertTrue(logText.contains("Rows written: 1200"));

        Map<String, Object> paused = airflow.setManagedOrExternalDagPaused("corp_sales_dbt", true);
        assertEquals(Boolean.TRUE, paused.get("isPaused"));
    }

    @Test
    void nativeAirflow3BackfillLifecycleCreatePauseUnpauseCancel()
    {
        Map<String, Object> created = airflow.createBackfill(
                "corp_sales_dbt", "2026-12-01T00:00:00Z", "2026-12-05T23:59:59Z", "failed", 3, false, Map.of("uqpJobId", "job-1"));
        assertEquals(42L, created.get("airflowBackfillId"));
        assertEquals("RUNNING", created.get("status"));
        assertEquals("failed", created.get("reprocessBehavior"));

        Map<String, Object> paused = airflow.controlBackfill(42L, "pause");
        assertEquals("PAUSED", paused.get("status"));
        assertEquals(Boolean.TRUE, paused.get("isPaused"));

        Map<String, Object> resumed = airflow.controlBackfill(42L, "unpause");
        assertEquals("RUNNING", resumed.get("status"));

        Map<String, Object> cancelled = airflow.controlBackfill(42L, "cancel");
        assertEquals("COMPLETED", cancelled.get("status"));

        assertThrows(WorkspaceApiException.class, () -> airflow.createBackfill(
                "corp_sales_dbt", "2026-12-01T00:00:00Z", "2026-12-05T23:59:59Z", "invalid", 1, false, Map.of()));
        assertThrows(WorkspaceApiException.class, () -> airflow.controlBackfill(42L, "drop"));
    }

    @Test
    void perJobHostedDagTriggerSucceedsOrReturnsNullForLegacyFallback()
    {
        hostedDagExists = true;
        Map<String, Object> ok = airflow.tryTriggerHostedPerJobDag(HOSTED_DAG, "uqp_run-perjob1", Map.of("runId", "run-perjob1"));
        assertNotNull(ok);
        assertEquals("queued", ok.get("state"));

        hostedDagExists = false;
        assertNull(airflow.tryTriggerHostedPerJobDag(HOSTED_DAG, "uqp_run-perjob1", Map.of()));
    }

    @Test
    void hostedRunSyncValidatesNativeBackfillRuns()
    {
        JsonNode row = WorkspaceJson.tryParse(WorkspaceJson.write(Map.of(
                "dag_id", HOSTED_DAG,
                "dag_run_id", "backfill__2026-12-01T00:00:00+00:00",
                "run_type", "backfill",
                "triggered_by", "backfill",
                "state", "success",
                "start_date", "2026-12-01T00:01:00Z",
                "end_date", "2026-12-01T00:03:00Z",
                "logical_date", "2026-12-01T00:00:00Z",
                "conf", Map.of("uqpJobId", "job-1"))));
        HostedRunSync.Run validated = HostedRunSync.validate(HOSTED_DAG, row);
        assertNotNull(validated);
        assertEquals("BACKFILL", validated.triggerType());
        assertEquals("SUCCEEDED", validated.status());
    }

    @Test
    void externalDagDiscoveryRequiresTenantOrPlatformAdmin() throws Exception
    {
        String base = "http://127.0.0.1:" + app.port() + "/ws/api/v1/airflow/external-dags";
        // Regular member forbidden
        assertEquals(403, get(base, cookie("alice")).statusCode());
        // Tenant admin allowed
        HttpResponse<String> leadResp = get(base, cookie("lead"));
        assertEquals(200, leadResp.statusCode());
        JsonNode body = WorkspaceJson.tryParse(leadResp.body());
        assertEquals(1, body.path("dags").size());
        assertEquals("corp_sales_dbt", body.path("dags").get(0).path("dagId").asText());
    }

    private String cookie(String account)
    {
        Instant now = Instant.now();
        return WorkspaceAuth.COOKIE_NAME + "="
                + auth.encodeCookie(new WorkspaceAuth.SessionCookie(account, "sid-" + account, now, now.plusSeconds(120)));
    }

    private HttpResponse<String> get(String url, String cookie) throws Exception
    {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).header("Cookie", cookie).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String backfillPayload(long id, boolean paused, String completedAt)
    {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("id", id);
        m.put("dag_id", "corp_sales_dbt");
        m.put("from_date", "2026-12-01T00:00:00Z");
        m.put("to_date", "2026-12-05T23:59:59Z");
        m.put("reprocess_behavior", "failed");
        m.put("max_active_runs", 3);
        m.put("run_backwards", false);
        m.put("is_paused", paused);
        m.put("completed_at", completedAt);
        m.put("created_at", "2026-12-28T00:00:00Z");
        m.put("updated_at", "2026-12-28T00:01:00Z");
        return WorkspaceJson.write(m);
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
