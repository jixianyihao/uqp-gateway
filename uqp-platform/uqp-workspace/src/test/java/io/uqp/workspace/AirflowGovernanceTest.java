package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.EngineeringRoutes;
import io.uqp.workspace.domain.engineering.EngineeringService;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AirflowGovernanceTest
{
    private static final String DAGS = "/ws/api/v1/airflow/dags";
    private static final String PAUSE = DAGS + "/shared/pause";
    private static final String DAG = "/api/v2/dags/shared";
    private static final String ACTIVE = """
            {"dag_id":"shared","is_stale":false,"has_import_errors":false,"is_paused":false,"scheduling_state":"active"}
            """;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<JsonNode> patches = new CopyOnWriteArrayList<>();
    private volatile boolean platformAdmin;
    private volatile String dag = ACTIVE;
    private volatile String receipt = "{\"dag_id\":\"shared\",\"dag_run_id\":\"r1\",\"state\":\"queued\"}";
    private volatile int readStatus = 200;
    private volatile boolean confirmPatch = true;
    private HttpServer upstream;
    private Javalin app;
    private AirflowClient airflow;
    private EngineeringService service;
    private WorkspaceAuth auth;
    private String cookie;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception
    {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String path = ex.getRequestURI().getPath();
            String user = path.substring(path.lastIndexOf('/') + 1);
            reply(ex, 200, WorkspaceJson.write(Map.of("account", user, "tenant", "sales",
                    "adminTenants", user.equals("lead") ? List.of("sales") : List.of(),
                    "platformAdmin", platformAdmin)));
        });
        upstream.createContext("/auth/token", ex -> reply(ex, 201, "{\"access_token\":\"shared-token\"}"));
        upstream.createContext("/api/v2/dags", ex -> {
            if (!"Bearer shared-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().toString();
            calls.add(ex.getRequestMethod() + " " + path);
            if ("PATCH".equals(ex.getRequestMethod())) {
                JsonNode patch = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                patches.add(patch);
                reply(ex, 200, confirmPatch
                        ? WorkspaceJson.write(Map.of("dag_id", "shared", "is_paused", patch.path("is_paused").asBoolean()))
                        : ACTIVE);
            }
            else if (path.equals(DAG + "/dagRuns")) {
                reply(ex, 200, receipt);
            }
            else {
                reply(ex, readStatus, dag);
            }
        });
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        var console = new ConsoleInternalClient(url, Files.writeString(temp.resolve("token"), "fixture"), http);
        auth = new WorkspaceAuth(new byte[32], null, null, console, url, "", http, Clock.systemUTC());
        airflow = new AirflowClient(new WorkspaceConfig.AirflowConfig(url, "runner", "fixture", "shared", ""), http);
        service = new EngineeringService(null, null, auth, null, airflow, null, null);
        app = WorkspaceApp.createServer(auth, null, null, console, null, null, null, "", "",
                List.of(new EngineeringRoutes(auth, null, service)::register), null).start("127.0.0.1", 0);
        cookie = session("alice");
    }

    @AfterEach
    void stop()
    {
        if (app != null) app.stop();
        if (upstream != null) upstream.stop(0);
        http.close();
    }

    @Test
    void loginAndTenantAdministrationDoNotGrantDagControl() throws Exception
    {
        request(DAGS, "", null, 401);
        for (String user : List.of(cookie, session("lead"))) {
            request(DAGS, user, null, 403);
            request(PAUSE, user, "{\"paused\":true}", 403);
            request(PAUSE, user, "{\"paused\":false}", 403);
        }
        assertTrue(calls.isEmpty(), calls.toString());
    }

    @Test
    void onlyConfiguredDagCanBeManagedAndRoleIsRechecked() throws Exception
    {
        platformAdmin = true;
        request(DAGS + "/foreign/pause", cookie, "{\"paused\":true}", 403);
        for (String body : List.of("{}", "{\"paused\":null}", "{\"paused\":\"false\"}", "{\"paused\":1}")) {
            request(PAUSE, cookie, body, 400);
        }
        assertTrue(calls.isEmpty(), calls.toString());
        JsonNode list = request(DAGS, cookie, null, 200).path("dags");
        assertEquals(1, list.size());
        assertEquals("shared", list.get(0).path("dagId").asText());
        assertTrue(request(PAUSE, cookie, "{\"paused\":true}", 200).path("isPaused").booleanValue());
        assertFalse(request(PAUSE, cookie, "{\"paused\":false}", 200).path("isPaused").booleanValue());
        platformAdmin = false;
        request(PAUSE, cookie, "{\"paused\":true}", 403);
        assertEquals(List.of("GET " + DAG, "PATCH " + DAG, "PATCH " + DAG), calls);
        assertEquals(List.of(WorkspaceJson.tryParse("{\"is_paused\":true}"),
                WorkspaceJson.tryParse("{\"is_paused\":false}")), patches);
    }

    @Test
    void adminCannotAssumeThatAnUnconfirmedPauseSucceeded() throws Exception
    {
        platformAdmin = true;
        confirmPatch = false;
        request(PAUSE, cookie, "{\"paused\":true}", 502);
        assertEquals(List.of("PATCH " + DAG), calls);
    }

    @Test
    void submissionCanNeverUnpauseOrUseAnUnknownDag()
    {
        assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("foreign", "r1", Map.of()));
        assertTrue(calls.isEmpty());
        for (String details : List.of(
                ACTIVE.replace("\"is_paused\":false", "\"is_paused\":true"),
                ACTIVE.replace("\"active\"", "\"draining\""),
                ACTIVE.replace("\"is_stale\":false", "\"is_stale\":true"),
                ACTIVE.replace("\"has_import_errors\":false", "\"has_import_errors\":true"),
                ACTIVE.replace("\"is_paused\":false,", ""),
                ACTIVE.replace("\"is_stale\":false,", ""),
                ACTIVE.replace("\"has_import_errors\":false,", ""),
                ACTIVE.replace("\"shared\"", "\"other\""),
                ACTIVE.replace("\"is_paused\":false", "\"is_paused\":\"false\""), "bad-json")) {
            dag = details;
            assertNoSubmission();
        }
        dag = ACTIVE;
        readStatus = 503;
        assertNoSubmission();
        readStatus = 200;
        assertEquals("r1", airflow.triggerDagRun("shared", "r1", Map.of()).get("dagRunId"));
        assertEquals(List.of("GET " + DAG, "POST " + DAG + "/dagRuns"), calls);
    }

    @Test
    void unverifiedSubmissionIsNeverAcceptedOrAutomaticallyResubmitted()
    {
        for (String invalid : List.of("bad-json", "{}", "{\"dag_run_id\":\"other\"}",
                "{\"dag_run_id\":\"r1\",\"dag_id\":\"foreign\"}")) {
            receipt = invalid;
            WorkspaceApiException error = assertThrows(WorkspaceApiException.class,
                    () -> airflow.triggerDagRun("shared", "r1", Map.of()));
            assertEquals("AIRFLOW_RUN_UNVERIFIED", error.code());
            assertEquals(List.of("GET " + DAG, "POST " + DAG + "/dagRuns"), calls);
            calls.clear();
        }
    }

    @Test
    void callerCannotSelectDirectExecutionWhenAirflowIsConfigured()
    {
        WorkspaceApiException error = assertThrows(WorkspaceApiException.class,
                () -> service.runJob(auth.authenticateCookie(cookie), "127.0.0.1", "j1", "sync_local"));
        assertEquals(400, error.status());
        assertTrue(calls.isEmpty());
    }

    private void assertNoSubmission()
    {
        assertThrows(WorkspaceApiException.class, () -> airflow.triggerDagRun("shared", "r1", Map.of()));
        assertEquals(List.of("GET " + DAG), calls);
        calls.clear();
    }

    private String session(String user)
    {
        Instant now = Instant.now();
        return auth.encodeCookie(new WorkspaceAuth.SessionCookie(user, "sid", now, now.plusSeconds(120)));
    }

    private JsonNode request(String path, String session, String body, int expected) throws Exception
    {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .header("Content-Type", "application/json");
        if (!session.isEmpty()) request.header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + session);
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return WorkspaceJson.tryParse(response.body());
    }

    private static void reply(HttpExchange ex, int status, String json) throws IOException
    {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
