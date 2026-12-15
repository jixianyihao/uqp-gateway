package io.uqp.workspace.domain.engineering;

import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Airflow3ClientTest
{
    private static final String SHA = "ab".repeat(32);
    private static final String PATH = "/airflow/api/v2/dags/warehouse.daily";
    private static final String DAG = """
            {"dag_id":"warehouse.daily","is_paused":false,"is_stale":false,"has_import_errors":false,
             "scheduling_state":"active","allowed_run_types":["scheduled","manual"],
             "bundle_name":"sales-git","bundle_version":"commit-a",
             "tags":[{"name":"sales"},{"name":"uqp-sha256:%s","dag_id":"warehouse.daily"}]}
            """.formatted(SHA);
    private static final String RUN = """
            {"dag_id":"warehouse.daily","dag_run_id":"uqp_123","state":"queued","bundle_version":"commit-a",
             "dag_versions":[{"dag_id":"warehouse.daily","bundle_name":"sales-git","bundle_version":"commit-a"}]}
            """;

    private record Response(int status, String body) {}

    private final Queue<Response> responses = new ConcurrentLinkedQueue<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpServer server;
    private String url;
    private Airflow3Client client;

    @BeforeEach
    void start() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Response response = responses.poll();
                if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                    response = new Response(400, "Unsupported upgrade request");
                }
                if (!List.of("Bearer service.token").equals(exchange.getRequestHeaders().get("Authorization"))) {
                    response = new Response(401, "invalid credentials");
                }
                if (response == null) {
                    response = new Response(500, "unexpected request");
                }
                byte[] data = response.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.status(), data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/airflow/";
        client = new Airflow3Client(url, "service.token", http);
    }

    @AfterEach
    void stop()
    {
        server.stop(0);
        http.close();
    }

    @Test
    void verifiesReleaseBeforeOneTriggerAndReadsOnlyThatRun()
    {
        responses.add(new Response(200, DAG));
        responses.add(new Response(200, RUN));
        responses.add(new Response(200, RUN.replace("queued", "success")));
        Airflow3Client.Run run = trigger();
        assertEquals(new Airflow3Client.Run("warehouse.daily", "uqp_123", "queued", "commit-a"), run);
        assertEquals("success", client.getDagRun(run.dagId(), run.dagRunId(), "sales-git", run.bundleVersion()).state());
        assertEquals(List.of("GET " + PATH, "POST " + PATH + "/dagRuns", "GET " + PATH + "/dagRuns/uqp_123"), calls);
        assertEquals(WorkspaceJson.tryParse("""
                {"dag_run_id":"uqp_123","logical_date":null,"bundle_version":"commit-a","conf":{"jobId":"123"}}
                """), WorkspaceJson.tryParse(bodies.get(1)));
        assertTrue(bodies.getFirst().isEmpty());
        assertTrue(bodies.getLast().isEmpty());
    }

    @Test
    void pausedDagCanBeInspectedButIsNeverUnpausedOrTriggered()
    {
        Response paused = new Response(200, DAG.replaceFirst("false", "true")
                .replace("\"active\"", "\"paused\"").replace("\"commit-a\"", "null"));
        responses.add(paused);
        responses.add(paused);
        assertEquals(new Airflow3Client.Dag("warehouse.daily", "sales-git", "", true),
                client.verifyDag("warehouse.daily", "sales-git", SHA));
        assertEquals("AIRFLOW_DAG_PAUSED", assertThrows(WorkspaceApiException.class, this::trigger).code());
        assertEquals(List.of("GET " + PATH, "GET " + PATH), calls);
    }

    @Test
    void drainingAndRestrictedDagsCanStillBeInspectedButNeverTriggered()
    {
        for (String dag : List.of(
                DAG.replace("\"active\"", "\"draining\""),
                DAG.replace("\"active\"", "\"paused\""),
                DAG.replace("\"active\"", "\"unknown\""),
                DAG.replace("\"active\"", "null"),
                DAG.replace("[\"scheduled\",\"manual\"]", "[\"scheduled\"]"),
                DAG.replace("[\"scheduled\",\"manual\"]", "[]"),
                DAG.replace("[\"scheduled\",\"manual\"]", "\"manual\""),
                DAG.replace("[\"scheduled\",\"manual\"]", "[null,\"manual\"]"),
                DAG.replace("\"commit-a\"", "null"),
                DAG.replace("\"commit-a\"", "\" \""),
                DAG.replace("\"bundle_version\":\"commit-a\",", ""))) {
            responses.add(new Response(200, dag));
            responses.add(new Response(200, dag));
            client.verifyDag("warehouse.daily", "sales-git", SHA);
            var error = assertThrows(WorkspaceApiException.class, this::trigger);
            assertEquals("dispatch_rejected", Airflow3Client.submissionFailureState(error));
        }
        responses.add(new Response(200, RUN.replace("queued", "success")));
        assertEquals("success", client.getDagRun("warehouse.daily", "uqp_123", "sales-git", "commit-a").state());
        assertTrue(calls.stream().allMatch(call -> call.startsWith("GET ")));
    }

    @Test
    void permitsUnrestrictedRunsAndPinsEachVerifiedVersionIndependently()
    {
        for (String version : List.of("commit-a", "commit-b")) {
            responses.add(new Response(200, DAG.replace("[\"scheduled\",\"manual\"]", "null").replace("commit-a", version)));
            responses.add(new Response(200, RUN.replace("commit-a", version)));
            assertEquals(version, trigger().bundleVersion());
            assertEquals(version, WorkspaceJson.tryParse(bodies.getLast()).path("bundle_version").textValue());
        }
        assertEquals(List.of("GET " + PATH, "POST " + PATH + "/dagRuns", "GET " + PATH, "POST " + PATH + "/dagRuns"), calls);
    }

    @Test
    void rejectsUnloadedMismatchedOrAmbiguousReleaseWithoutPosting()
    {
        responses.add(new Response(404, "{}"));
        assertEquals(409, assertThrows(WorkspaceApiException.class, this::trigger).status());
        for (String response : List.of(
                DAG.replace("warehouse.daily", "other.dag"),
                DAG.replace("sales-git", "hr-git"),
                DAG.replace("\"sales-git\"", "null"),
                DAG.replace("\"commit-a\"", "123"),
                DAG.replace("uqp-sha256:", "old:"),
                DAG.replace(SHA, SHA + "0"),
                DAG.replace("sales\"", "uqp-sha256:" + "0".repeat(64) + "\""),
                DAG.replace("\"is_stale\":false", "\"is_stale\":true"),
                DAG.replace("\"has_import_errors\":false", "\"has_import_errors\":true"),
                DAG.replace("\"is_paused\":false", "\"is_paused\":\"false\""),
                DAG.replace("\"is_paused\":false,", ""),
                "invalid")) {
            responses.add(new Response(200, response));
            var error = assertThrows(WorkspaceApiException.class, this::trigger);
            assertFalse("unknown".equals(Airflow3Client.submissionFailureState(error)));
        }
        assertTrue(calls.stream().allMatch(("GET " + PATH)::equals));
    }

    @Test
    void rejectsUnverifiedRunIdentityOrStateOnBothPostAndGet()
    {
        for (String response : List.of(
                RUN.replace("warehouse.daily", "other.dag"),
                RUN.replace("\"dag_id\":\"warehouse.daily\",", ""),
                RUN.replace("uqp_123", "uqp_456"),
                RUN.replace("\"dag_run_id\":\"uqp_123\",", ""),
                RUN.replace("queued", "unknown"),
                RUN.replace("\"state\":\"queued\",", ""))) {
            responses.add(new Response(200, DAG));
            responses.add(new Response(200, response));
            responses.add(new Response(200, response));
            assertEquals("AIRFLOW_RUN_UNVERIFIED", assertThrows(WorkspaceApiException.class, this::trigger).code());
            assertEquals("AIRFLOW_RUN_UNVERIFIED", assertThrows(WorkspaceApiException.class,
                    () -> client.getDagRun("warehouse.daily", "uqp_123", "sales-git", "commit-a")).code());
        }
    }

    @Test
    void readsOnlyThePinnedBundleAndVersionWithoutResolvingTheCurrentDag()
    {
        assertThrows(WorkspaceApiException.class, () -> client.getDagRun("warehouse.daily", "uqp_123", "sales-git", null));
        assertThrows(WorkspaceApiException.class, () -> client.getDagRun("warehouse.daily", "uqp_123", " ", "commit-a"));
        assertTrue(calls.isEmpty());
        for (String body : List.of(
                RUN.replaceFirst("commit-a", "commit-b"),
                RUN.replaceFirst("\"commit-a\"", "null"),
                RUN.replace("\"bundle_version\":\"commit-a\",", ""),
                RUN.replace("sales-git", "another-git"),
                RUN.replace("\"dag_versions\":[", "\"bundle_name\":\"another-git\",\"dag_versions\":["),
                RUN.replace("\"dag_versions\":[", "\"dag_versions\":[{\"dag_id\":\"warehouse.daily\",\"bundle_name\":\"sales-git\",\"bundle_version\":\"commit-b\"},"),
                RUN.replace("\"dag_versions\":[", "\"dag_versions\":null,\"unused\":["))) {
            responses.add(new Response(200, body.replace("queued", "success")));
            assertEquals("AIRFLOW_RUN_VERSION_MISMATCH", assertThrows(WorkspaceApiException.class,
                    () -> client.getDagRun("warehouse.daily", "uqp_123", "sales-git", "commit-a")).code());
        }
        assertTrue(calls.stream().allMatch(("GET " + PATH + "/dagRuns/uqp_123")::equals));
    }

    @Test
    void refusesToPostIfTheVersionCouldNotBeRecorded()
    {
        responses.add(new Response(200, DAG));
        assertThrows(IllegalStateException.class, () -> client.triggerDagRun("warehouse.daily", "sales-git", SHA,
                "uqp_123", Map.of(), version -> {
                    assertEquals("commit-a", version);
                    throw new IllegalStateException("not persisted");
                }));
        assertEquals(List.of("GET " + PATH), calls);
    }

    @Test
    void confirmedAirflowRejectionsAreTerminalAndNeverCauseAnUnpinnedRetry()
    {
        for (int status : List.of(400, 401, 403, 404, 422)) {
            calls.clear();
            responses.add(new Response(200, DAG));
            responses.add(new Response(status, status == 422
                    ? "{\"detail\":[{\"loc\":[\"body\"],\"msg\":\"private payload\",\"type\":\"missing\"}]}"
                    : "{\"detail\":\"private payload\"}"));
            var error = assertThrows(WorkspaceApiException.class, this::trigger);
            assertEquals("AIRFLOW_TRIGGER_REJECTED", error.code());
            assertEquals("dispatch_rejected", Airflow3Client.submissionFailureState(error));
            assertFalse(error.getMessage().contains("private payload"));
            assertEquals(List.of("GET " + PATH, "POST " + PATH + "/dagRuns"), calls);
            assertEquals("commit-a", WorkspaceJson.tryParse(bodies.getLast()).path("bundle_version").textValue());
        }
    }

    @Test
    void neverResubmitsAfterConflictVersionDriftOrUncertainOutcome()
    {
        for (Response response : List.of(
                new Response(200, RUN.replace("commit-a", "commit-b")),
                new Response(200, RUN.replaceFirst("\"commit-a\"", "null")),
                new Response(200, RUN.replaceFirst("\"commit-a\"", "123")),
                new Response(200, RUN.replace("sales-git", "hr-git")),
                new Response(400, "{}"),
                new Response(404, "private payload"),
                new Response(422, "{\"detail\":[]}"),
                new Response(408, "{\"detail\":\"private payload\"}"),
                new Response(409, "private payload"),
                new Response(503, "private payload"))) {
            calls.clear();
            responses.add(new Response(200, DAG));
            responses.add(response);
            WorkspaceApiException error = assertThrows(WorkspaceApiException.class, this::trigger);
            assertEquals(response.status() == 409 ? 409 : 502, error.status());
            assertEquals("unknown", Airflow3Client.submissionFailureState(error));
            assertFalse(error.getMessage().contains("private payload"));
            assertEquals(List.of("GET " + PATH, "POST " + PATH + "/dagRuns"), calls);
        }
    }

    @Test
    void rejectsUnsafeConfigurationAndInvalidIdentifiersLocally()
    {
        try (HttpClient redirecting = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
                HttpClient cookies = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            for (Airflow3Client disabled : List.of(
                    new Airflow3Client(url, "", http),
                    new Airflow3Client(url, "token\r\nOther: value", http),
                    new Airflow3Client(url.replace("://", "://user:pass@"), "service.token", http),
                    new Airflow3Client(url, "service.token", redirecting),
                    new Airflow3Client(url, "service.token", cookies))) {
                assertFalse(disabled.isEnabled());
                assertEquals(503, assertThrows(WorkspaceApiException.class,
                        () -> disabled.getDagRun("dag", "run", "sales-git", "commit-a")).status());
            }
        }
        assertThrows(WorkspaceApiException.class, () -> client.verifyDag("dag", "sales-git", SHA.toUpperCase()));
        assertThrows(WorkspaceApiException.class, () -> client.getDagRun("../dag", "run", "sales-git", "commit-a"));
        assertThrows(WorkspaceApiException.class, () -> client.triggerDagRun("dag", "sales-git", SHA, "..", null));
        assertTrue(calls.isEmpty());
    }

    private Airflow3Client.Run trigger()
    {
        return client.triggerDagRun("warehouse.daily", "sales-git", SHA, "uqp_123", Map.of("jobId", "123"));
    }
}
