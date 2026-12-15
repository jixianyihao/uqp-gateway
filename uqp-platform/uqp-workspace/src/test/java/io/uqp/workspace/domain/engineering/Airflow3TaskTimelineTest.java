package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Airflow3TaskTimelineTest
{
    private static final Instant ORIGIN = Instant.parse("2026-12-07T00:00:00Z");
    private static final String PATH = "GET /api/v2/dags/uqp_daily/dagRuns/uqp_123/taskInstances?limit=100&offset=";
    private final Queue<String> responses = new ConcurrentLinkedQueue<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpServer server;
    private Airflow3Client client;

    @BeforeEach
    void start() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                String body = responses.poll();
                int status = body == null ? 503 : 200;
                if (!List.of("Bearer scheduler.token").equals(exchange.getRequestHeaders().get("Authorization"))) status = 401;
                byte[] bytes = (body == null ? "secret failure detail" : body).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        client = new Airflow3Client("http://127.0.0.1:" + server.getAddress().getPort(), "scheduler.token", http);
    }

    @AfterEach
    void close()
    {
        server.stop(0);
        http.close();
    }

    private static ObjectNode task(String key, String state)
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("dag_id", "uqp_daily").put("dag_run_id", "uqp_123")
                .put("task_id", "node_" + key).put("map_index", -1).put("state", state)
                .put("hostname", "secret").put("rendered_fields", "secret").put("log", "secret");
    }

    private void page(int total, ObjectNode... instances)
    {
        responses.add(WorkspaceJson.write(Map.of("total_entries", total, "task_instances", instances)));
    }

    private List<Map<String, Object>> timeline(String... keys)
    {
        return client.taskTimeline("uqp_daily", "uqp_123", ORIGIN, Set.of(keys));
    }

    @Test
    void projectsOnlyApprovedNodesAcrossPagesEvenWhenTheServerCapsPageSize()
    {
        page(4, task("clean", "success").put("try_number", 2)
                        .put("queued_when", "2026-12-07T00:00:01.250Z")
                        .put("start_date", "2026-12-07T08:00:03+08:00")
                        .put("end_date", "2026-12-07T00:00:04.125Z").put("duration", 1.125),
                task("not_approved", "failed"));
        page(4, task("daily", "upstream_failed").put("try_number", 0),
                task("daily", "success").put("task_id", "daily"));
        assertEquals(List.of(
                Map.of("taskKey", "clean", "status", "SUCCEEDED", "attempts", 2L, "queueMs", 1750L,
                        "offsetMs", 3000L, "durationMs", 1125L),
                Map.of("taskKey", "daily", "status", "SKIPPED", "attempts", 0L)), timeline("daily", "clean"));
        assertEquals(List.of(PATH + "0&order_by=id", PATH + "2&order_by=id"), calls);
    }

    @Test
    void keepsNullAndUnknownStatesDistinctFromSuccessAndNeverInventsElapsedTime()
    {
        page(7, task("a", "running").put("start_date", ORIGIN.toString()).putNull("end_date"),
                task("b", "failed").put("duration", 0.375),
                task("c", "up_for_retry").put("try_number", 1),
                task("d", null), task("e", "secret status"),
                task("f", "skipped").put("start_date", ORIGIN.toString()).put("end_date", ORIGIN.plusMillis(120).toString()),
                task("g", "awaiting_input"));
        assertEquals(List.of(
                Map.of("taskKey", "a", "status", "RUNNING", "offsetMs", 0L),
                Map.of("taskKey", "b", "status", "FAILED", "durationMs", 375L),
                Map.of("taskKey", "c", "status", "QUEUED", "attempts", 1L),
                Map.of("taskKey", "d", "status", "UNKNOWN"),
                Map.of("taskKey", "e", "status", "UNKNOWN"),
                Map.of("taskKey", "f", "status", "SKIPPED", "offsetMs", 0L, "durationMs", 120L),
                Map.of("taskKey", "g", "status", "QUEUED")),
                timeline("a", "b", "c", "d", "e", "f", "g"));
    }

    @Test
    void omitsInvalidUnsafeOrContradictoryMeasurements()
    {
        page(4, task("a", "failed").put("start_date", ORIGIN.minusSeconds(1).toString())
                        .put("end_date", ORIGIN.minusSeconds(2).toString()).put("queued_when", ORIGIN.toString())
                        .put("try_number", -1).put("duration", 1),
                task("b", "failed").put("start_date", "invalid").put("duration", -2).put("try_number", 1.5),
                task("c", "failed").put("start_date", Instant.MAX.toString())
                        .put("try_number", 1L << 53).put("duration", 1e20),
                task("d", "failed").put("start_date", ORIGIN.minusSeconds(1).toString())
                        .put("end_date", ORIGIN.toString()).put("duration", 33));
        var rows = timeline("a", "b", "c", "d");
        assertEquals(4, rows.size());
        for (var row : rows) assertEquals(Set.of("taskKey", "status"), row.keySet());
    }

    @Test
    void rejectsForeignRunsMappedInstancesDuplicatesAndIncompletePages()
    {
        for (var invalid : List.of(task("clean", "success").put("dag_id", "other"),
                task("clean", "success").put("dag_run_id", "other"),
                task("clean", "success").put("map_index", 0),
                task("clean", "success").putNull("map_index"))) {
            page(1, invalid);
            assertUnverified();
        }
        page(2, task("clean", "success"));
        page(2, task("clean", "failed"));
        assertUnverified();
        page(2, task("clean", "success"));
        page(2);
        assertUnverified();
        page(2, task("clean", "success"));
        page(3, task("other", "success"));
        assertUnverified();
        responses.add("{\"task_instances\":[],\"error\":\"secret\"}");
        assertUnverified();
        assertUnverified(); // HTTP 503
    }

    private void assertUnverified()
    {
        var error = assertThrows(WorkspaceApiException.class, () -> timeline("clean"));
        assertEquals(502, error.status());
        assertEquals("AIRFLOW_TIMELINE_UNVERIFIED", error.code());
        assertFalse(error.getMessage().contains("secret"));
    }

    @Test
    void refusesWildcardsAndInvalidKeysBeforeCallingAirflow()
    {
        assertTrue(timeline().isEmpty());
        assertThrows(WorkspaceApiException.class, () -> client.taskTimeline("uqp_daily", "~", ORIGIN, Set.of("clean")));
        assertThrows(WorkspaceApiException.class, () -> client.taskTimeline("../dag", "uqp_123", ORIGIN, Set.of("clean")));
        assertThrows(WorkspaceApiException.class, () -> timeline("../node"));
        assertTrue(calls.isEmpty());
        page(0);
        assertTrue(timeline("clean").isEmpty());
    }
}
