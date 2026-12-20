package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.analytics.AnalyticsRoutes;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.domain.analytics.JupyterInstanceClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JupyterRoutesTest
{
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicBoolean provisioned = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<String> pendingState = new AtomicReference<>("");
    private final AtomicReference<JsonNode> execution = new AtomicReference<>();
    private Javalin upstream;
    private Javalin app;
    private String cookie;

    @AfterEach
    void stop()
    {
        if (app != null) app.stop();
        if (upstream != null) upstream.stop();
        http.close();
    }

    @Test
    void hubSessionUsesTheSignedInUserForFilesAndKernelMessages(@TempDir Path dir) throws Exception
    {
        upstream = fakeHub();
        String url = "http://127.0.0.1:" + upstream.port();
        var console = new ConsoleInternalClient(url, Files.writeString(dir.resolve("token"), "fixture"), http);
        var auth = new WorkspaceAuth(new byte[32], null, null, console, url, "", http, Clock.systemUTC());
        Instant now = Instant.now();
        cookie = auth.encodeCookie(new WorkspaceAuth.SessionCookie("alice", "sid", now, now.plusSeconds(120)));
        var hub = new JupyterInstanceClient(new WorkspaceConfig.JupyterConfig(url, url, "fixture", "hub"), http);
        var routes = new AnalyticsRoutes(auth, new AnalyticsStore(null), null, hub, null, null);
        app = WorkspaceApp.createServer(auth, null, null, console, null, null, null, "", "",
                List.of(routes::register), null).start("127.0.0.1", 0);

        // First-time enterprise OAuth2 user: not yet provisioned in JupyterHub (404 -> STOPPED, healthy=true).
        JsonNode initial = request("status", null);
        assertTrue(initial.path("enabled").asBoolean());
        assertTrue(initial.path("healthy").asBoolean());
        assertEquals("STOPPED", initial.path("state").asText());
        assertFalse(initial.path("userProvisioned").asBoolean());
        assertEquals("hub", initial.path("mode").asText());

        // Executing before server starts must return crisp 409 JUPYTER_SERVER_NOT_RUNNING.
        JsonNode notRunning = requestExpect("execute", Map.of("code", "print(1)"), 409);
        assertEquals("JUPYTER_SERVER_NOT_RUNNING", notRunning.path("code").asText());

        // Starting auto-provisions the user (POST /hub/api/users/alice) and handles async 202 STARTING state.
        pendingState.set("spawn");
        JsonNode starting = request("start", Map.of());
        assertTrue(provisioned.get());
        assertEquals("STARTING", starting.path("state").asText());
        assertEquals("JUPYTER_SERVER_STARTING", requestExpect("execute", Map.of("code", "print(1)"), 409).path("code").asText());

        // Idempotent start while already spawning/running succeeds even if Hub returns 400.
        pendingState.set("");
        running.set(true);
        JsonNode started = request("start", Map.of());
        assertTrue(running.get());
        assertEquals("RUNNING", started.path("state").asText());
        assertEquals(url + "/user/alice/lab", started.path("publicUrl").asText());
        assertEquals("kernel-1", started.at("/kernels/0/id").asText());
        JsonNode files = request("files?path=reports", null).path("files");
        assertEquals(1, files.size());
        assertEquals("reports/sales.ipynb", files.at("/0/path").asText());
        assertEquals("notebook", files.at("/0/type").asText());

        JsonNode result = request("execute", Map.of("kernelId", "kernel-1", "code", "fixture only", "timeoutMs", 5000));
        assertEquals("SUCCEEDED", result.path("status").asText(), result::toString);
        assertEquals("kernel-1", result.path("kernelId").asText());
        assertEquals("sample output", result.path("stdout").asText());
        JsonNode sent = execution.get();
        assertEquals("execute_request", sent.at("/header/msg_type").asText());
        assertEquals("alice", sent.at("/metadata/uqp_account").asText());
        assertEquals("sales", sent.at("/metadata/uqp_tenant").asText());
        assertEquals("fixture only", sent.at("/content/code").asText());

        JsonNode stopped = request("stop", Map.of());
        assertFalse(running.get());
        assertEquals("STOPPED", stopped.path("state").asText());
        assertTrue(stopped.path("kernels").isEmpty());
    }

    private Javalin fakeHub()
    {
        return Javalin.create(cfg -> {
            cfg.jsonMapper(new JavalinJackson(WorkspaceJson.MAPPER, false));
            var routes = cfg.routes;
            routes.get("/internal/v1/workspace/identity/alice", ctx ->
                    ctx.json(Map.of("account", "alice", "tenant", "sales")));
            routes.post("/hub/api/users/alice", ctx -> {
                provisioned.set(true);
                ctx.status(201).json(Map.of("name", "alice"));
            });
            routes.post("/hub/api/users/alice/server", ctx -> {
                if (!provisioned.get()) {
                    ctx.status(404).json(Map.of("status", 404, "message", "No such user: alice"));
                    return;
                }
                if (running.get()) {
                    ctx.status(400).json(Map.of("status", 400, "message", "alice is already running"));
                    return;
                }
                if ("spawn".equals(pendingState.get())) {
                    ctx.status(202);
                    return;
                }
                running.set(true);
                ctx.status(201);
            });
            routes.delete("/hub/api/users/alice/server", ctx -> {
                running.set(false);
                pendingState.set("");
                ctx.status(204);
            });
            routes.get("/hub/api/users/alice", ctx -> {
                if (!provisioned.get()) {
                    ctx.status(404).json(Map.of("status", 404, "message", "No such user: alice"));
                    return;
                }
                String pending = pendingState.get();
                Map<String, Object> serverObj = running.get()
                        ? Map.of("ready", true, "pending", "", "url", "/user/alice/")
                        : Map.of("ready", false, "pending", pending, "url", "");
                ctx.json(Map.of(
                        "name", "alice",
                        "server", running.get() ? "/user/alice/" : "",
                        "pending", pending,
                        "servers", Map.of("", serverObj)));
            });
            routes.get("/user/alice/api/kernels", ctx -> ctx.json(List.of(Map.of("id", "kernel-1", "name", "python3"))));
            routes.get("/user/alice/api/contents", ctx -> ctx.json(Map.of("content", List.of())));
            routes.get("/user/alice/api/contents/reports", ctx -> ctx.json(Map.of("content", List.of(
                    Map.of("name", "sales.ipynb", "path", "reports/sales.ipynb", "type", "notebook")))));
            // Match the request ID and replay fixed events only. No kernel or interpreter is started.
            routes.ws("/user/alice/api/kernels/kernel-1/channels", ws -> ws.onMessage(ctx -> {
                JsonNode message = WorkspaceJson.tryParse(ctx.message());
                execution.set(message);
                var parent = Map.of("msg_id", message.at("/header/msg_id").asText());
                ctx.send(WorkspaceJson.write(Map.of("parent_header", parent, "msg_type", "stream",
                        "content", Map.of("name", "stdout", "text", "sample output"))));
                ctx.send(WorkspaceJson.write(Map.of("parent_header", parent, "msg_type", "status",
                        "content", Map.of("execution_state", "idle"))));
            }));
        }).start("127.0.0.1", 0);
    }

    private JsonNode request(String path, Map<String, ?> body) throws Exception
    {
        return requestExpect(path, body, 200);
    }

    private JsonNode requestExpect(String path, Map<String, ?> body, int expectedStatus) throws Exception
    {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ws/api/v1/jupyter/" + path))
                .timeout(Duration.ofSeconds(15))
                .header("Cookie", WorkspaceAuth.COOKIE_NAME + "=" + cookie);
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(body)));
        }
        var reply = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, reply.statusCode(), reply.body());
        return WorkspaceJson.MAPPER.readTree(reply.body());
    }
}
