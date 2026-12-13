package io.uqp.workspace.domain.ai;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.OutboundUrlGuard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for AI Gateway, Playground, and Agents.
 */
public final class AiRoutes
{
    private final WorkspaceAuth auth;
    private final AiStore store;
    private final AiGatewayService service;

    public AiRoutes(WorkspaceAuth auth, AiStore store, AiGatewayService service)
    {
        this.auth = auth;
        this.store = store;
        this.service = service;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/ai/endpoints", this::listEndpoints);
        app.post("/ws/api/v1/ai/endpoints", this::createEndpoint);
        app.put("/ws/api/v1/ai/endpoints/{id}", this::updateEndpoint);
        app.delete("/ws/api/v1/ai/endpoints/{id}", this::deleteEndpoint);
        app.post("/ws/api/v1/ai/endpoints/{id}/probe", this::probeEndpoint);
        app.post("/ws/api/v1/ai/chat", this::chat);
        app.get("/ws/api/v1/ai/usage", this::listUsage);

        app.get("/ws/api/v1/playground/sessions", this::listPlaygroundSessions);
        app.post("/ws/api/v1/playground/sessions", this::savePlaygroundSession);
        app.delete("/ws/api/v1/playground/sessions/{id}", this::deletePlaygroundSession);

        app.get("/ws/api/v1/agents", this::listAgents);
        app.post("/ws/api/v1/agents", this::createAgent);
        app.delete("/ws/api/v1/agents/{id}", this::deleteAgent);
        app.post("/ws/api/v1/agents/{id}/run", this::runAgent);
    }

    private void listEndpoints(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("endpoints", store.listEndpoints(u)));
    }

    private void createEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        OutboundUrlGuard.validate(body.path("baseUrl").asText(""));
        String rawKey = body.path("apiKey").asText("").trim();
        String enc = rawKey.isEmpty() ? null : auth.encryptSecret(rawKey);
        ctx.status(201).json(store.createEndpoint(u.tenant(), u.account(), body, enc, OutboundUrlGuard.maskSecretHint(rawKey)));
    }

    private void updateEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        if (body.has("baseUrl") && !body.path("baseUrl").asText("").isBlank()) {
            OutboundUrlGuard.validate(body.path("baseUrl").asText(""));
        }
        String rawKey = body.has("apiKey") ? body.path("apiKey").asText("").trim() : "";
        String enc = rawKey.isEmpty() ? null : auth.encryptSecret(rawKey);
        String hint = rawKey.isEmpty() ? null : OutboundUrlGuard.maskSecretHint(rawKey);
        ctx.json(store.updateEndpoint(u, ctx.pathParam("id"), body, enc, hint));
    }

    private void deleteEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deleteEndpoint(u, ctx.pathParam("id"));
        ctx.status(204);
    }

    private void probeEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.probeEndpoint(u, ctx.pathParam("id")));
    }

    private void chat(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        List<Map<String, String>> messages = new ArrayList<>();
        JsonNode arr = body.get("messages");
        if (arr != null && arr.isArray()) {
            for (JsonNode m : arr) {
                messages.add(Map.of("role", m.path("role").asText("user"), "content", m.path("content").asText("")));
            }
        }
        else if (body.has("prompt")) {
            messages.add(Map.of("role", "user", "content", body.path("prompt").asText("")));
        }
        if (messages.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_MESSAGES", "对话消息不能为空");
        }
        ctx.json(service.chatCompletion(
                u,
                body.path("endpointId").asText("builtin-uqp-sql"),
                body.path("source").asText("PLAYGROUND"),
                body.path("systemPrompt").asText(""),
                messages,
                body.path("temperature").asDouble(0.2),
                body.path("maxTokens").asInt(1024)));
    }

    private void listUsage(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("usage", store.listUsage(u, intParam(ctx, "limit", 100))));
    }

    private void listPlaygroundSessions(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("sessions", store.listPlaygroundSessions(u.tenant(), u.account())));
    }

    private void savePlaygroundSession(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(store.savePlaygroundSession(u.tenant(), u.account(), parseBody(ctx)));
    }

    private void deletePlaygroundSession(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deletePlaygroundSession(u.tenant(), u.account(), ctx.pathParam("id"));
        ctx.status(204);
    }

    private void listAgents(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("agents", store.listAgents(u)));
    }

    private void createAgent(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.createAgent(u.tenant(), u.account(), parseBody(ctx)));
    }

    private void deleteAgent(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deleteAgent(u, ctx.pathParam("id"));
        ctx.status(204);
    }

    private void runAgent(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.runAgent(u, clientIp(ctx), ctx.pathParam("id"), parseBody(ctx).path("input").asText("")));
    }
}
