package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AirflowClientVersionTest
{
    private static final String DAG = "/api/v2/dags/shared";
    private static final String RUNS = DAG + "/dagRuns";
    private static final String RUN = RUNS + "/uqp_run-1";
    private static final String TASKS = RUN + "/taskInstances";
    private static final String ACTIVE = """
            {"dag_id":"shared","is_paused":false,"scheduling_state":"active","is_stale":false,"has_import_errors":false,"timetable_summary":"@daily"}
            """;
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicInteger grants = new AtomicInteger();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private AirflowClient airflow;
    private AirflowConfig config;
    private String base;
    private volatile String dag = ACTIVE;
    private volatile int authStatus = 201;
    private volatile int postStatus = 200;
    private volatile int rejectedTokens;
    private volatile JsonNode payload;
    private volatile String taskDag = "shared";

    @BeforeEach
    void start() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                respond(ex);
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        config = new AirflowConfig(base, "runner", "test-password", "shared", base);
        airflow = new AirflowClient(config, http);
    }

    private void respond(HttpExchange ex) throws IOException
    {
        if (ex.getRequestHeaders().containsKey("Upgrade")) {
            reply(ex, 400, Map.of("detail", "Unsupported upgrade request"));
            return;
        }
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        String accept = ex.getRequestHeaders().getFirst("Accept");
        calls.add(method + " " + path);
        var body = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        if ("POST".equals(method) && "/auth/token".equals(path)) {
            if (auth != null || body == null || body.size() != 2 || !"runner".equals(body.path("username").textValue())
                    || !"test-password".equals(body.path("password").textValue())) {
                reply(ex, 400, Map.of());
                return;
            }
            reply(ex, authStatus, Map.of("access_token", "fixture-token-" + grants.incrementAndGet(), "detail", "test-password"));
            return;
        }
        if (!("Bearer fixture-token-" + grants.get()).equals(auth) || grants.get() <= rejectedTokens) {
            reply(ex, 401, Map.of("detail", "fixture-token"));
            return;
        }
        switch (method + " " + path) {
            case "GET /api/v2/monitor/health" -> reply(ex, 200, Map.of("metadatabase", Map.of("status", "healthy"),
                    "scheduler", Map.of("status", "healthy")));
            case "GET " + DAG -> reply(ex, 200, WorkspaceJson.tryParse(dag));
            case "PATCH " + DAG -> reply(ex, 200, Map.of("dag_id", "shared", "is_paused", body.get("is_paused")));
            case "POST " + RUNS -> {
                payload = body;
                reply(ex, postStatus, Map.of("dag_id", "shared", "dag_run_id", "uqp_run-1", "state", "queued"));
            }
            case "GET " + RUN -> reply(ex, 200, Map.of("dag_id", "shared", "dag_run_id", "uqp_run-1", "state", "success"));
            case "GET " + TASKS -> reply(ex, 200, Map.of("task_instances", List.of(Map.of("dag_id", taskDag,
                    "dag_run_id", "uqp_run-1", "task_id", "compute", "map_index", -1, "try_number", 2, "state", "success"))));
            case "GET " + TASKS + "/compute/logs/2" -> reply(ex, "application/json".equals(accept) ? 200 : 406,
                    Map.of("continuation_token", "internal-only", "content", List.of(
                            Map.of("event", "INFO total=4", "extra", "untrusted"),
                            Map.of("event", "INFO Authorization: Bearer fixture-token-1"),
                            Map.of("event", "SELECT confidential FROM private_table"))));
            case "GET " + TASKS + "/compute/logs/1" -> reply(ex, 200, Map.of("content", List.of("INFO start", "x".repeat(9000))));
            default -> reply(ex, 404, Map.of());
        }
    }

    private static void reply(HttpExchange exchange, int code, Object body) throws IOException
    {
        byte[] bytes = WorkspaceJson.write(body).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @AfterEach
    void stop()
    {
        server.stop(0);
        http.close();
    }

    @Test
    void healthPauseTriggerPollAndStructuredLogsShareTheAirflow3Grant()
    {
        assertEquals(true, airflow.status().get("healthy"));
        assertEquals("@daily", airflow.listDags().getFirst().get("schedule"));
        airflow.setPaused(true);
        airflow.setPaused(false);
        var result = airflow.triggerDagRun("shared", "uqp_run-1", Map.of("tenant", "terminal"));
        assertEquals("queued", result.get("state"));
        assertEquals(base + "/dags/shared/runs/uqp_run-1", result.get("airflowUiUrl"));
        assertEquals(WorkspaceJson.tryParse("""
                {"dag_run_id":"uqp_run-1","logical_date":null,"conf":{"tenant":"terminal"}}
                """), payload);
        var completed = airflow.waitForDagRun("shared", "uqp_run-1", 10_000);
        assertEquals("success", completed.get("state"));
        String output = WorkspaceJson.write(completed);
        assertTrue(output.contains("INFO total=4"));
        assertTrue(output.contains("[REDACTED]"));
        for (String hidden : List.of("fixture-token", "test-password", "internal-only", "untrusted", "private_table")) {
            assertFalse(output.contains(hidden));
        }
        String log = airflow.getTaskLog("shared", "uqp_run-1", "compute", 1);
        assertTrue(log.startsWith("INFO start"));
        assertTrue(log.endsWith("[truncated]") && log.length() <= 8000);
        assertEquals(1, grants.get());
        assertEquals(2, calls.stream().filter(c -> c.equals("PATCH " + DAG)).count());
        assertEquals(1, calls.stream().filter(c -> c.equals("POST " + RUNS)).count());
    }

    @Test
    void onlyRefreshesOnAuthenticationFailureAndNeverRepeatsAnUncertainSubmission()
    {
        authStatus = 200;
        rejectedTokens = 1;
        postStatus = 503;
        var error = assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("shared", "uqp_run-1", Map.of()));
        assertEquals("AIRFLOW_TRIGGER_FAILED", error.code());
        assertEquals(List.of("POST /auth/token", "GET " + DAG, "POST /auth/token", "GET " + DAG, "POST " + RUNS), calls);
        rejectedTokens = 99;
        assertThrows(WorkspaceApiException.class, airflow::listDags);
        assertEquals(3, grants.get());
    }

    @Test
    void cannotLeakCredentialsThroughRedirectsOrUpstreamErrors()
    {
        try (var redirecting = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build()) {
            assertThrows(IllegalArgumentException.class, () -> new AirflowClient(config, redirecting));
        }
        authStatus = 403;
        var health = airflow.status();
        assertEquals(false, health.get("healthy"));
        assertFalse(config.toString().contains("test-password"));
        assertFalse(health.toString().contains("test-password"));
        assertFalse(health.toString().contains("fixture-token"));
        assertEquals(List.of("POST /auth/token"), calls);
    }

    @Test
    void drainingPreventsSubmissionButExistingRunsAndLogsStayReadable()
    {
        dag = ACTIVE.replace("\"active\"", "\"draining\"");
        var error = assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("shared", "uqp_run-1", Map.of()));
        assertEquals("AIRFLOW_DAG_UNAVAILABLE", error.code());
        assertFalse(calls.contains("POST " + RUNS));
        assertFalse(calls.contains("PATCH " + DAG));
        var finished = airflow.waitForDagRun("shared", "uqp_run-1", 10_000);
        assertEquals("success", finished.get("state"));
        assertTrue(WorkspaceJson.write(finished).contains("INFO total=4"));
    }

    @Test
    void disabledClientNeverCallsAirflow()
    {
        var disabled = new AirflowClient(AirflowConfig.DISABLED, http);
        assertFalse(disabled.isEnabled());
        assertEquals(false, disabled.status().get("healthy"));
        assertTrue(disabled.listDags().isEmpty());
        assertThrows(WorkspaceApiException.class, () -> disabled.triggerDagRun("shared", "uqp_run-1", Map.of()));
        assertTrue(calls.isEmpty());
    }

    @Test
    void rejectsUnknownOrStaleTargetsBeforeLaunchingOrReadingLogs()
    {
        assertThrows(WorkspaceApiException.class, () -> airflow.getDagRun("foreign", "uqp_run-1"));
        assertThrows(WorkspaceApiException.class, () -> airflow.listTaskInstances("shared", "~"));
        assertThrows(WorkspaceApiException.class, () -> airflow.getTaskLog("shared", "uqp_run-1", "..", 1));
        assertTrue(calls.isEmpty());
        for (String field : List.of("is_paused", "is_stale", "has_import_errors")) {
            dag = ACTIVE.replace("\"" + field + "\":false", "\"" + field + "\":true");
            assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("shared", "uqp_run-1", Map.of()));
        }
        dag = "{\"dag_id\":\"shared\",\"is_paused\":false}";
        assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("shared", "uqp_run-1", Map.of()));
        taskDag = "foreign";
        assertThrows(WorkspaceApiException.class, () -> airflow.listTaskInstances("shared", "uqp_run-1"));
        assertFalse(calls.contains("POST " + RUNS));
        assertFalse(calls.contains("PATCH " + DAG));
    }
}
