package io.uqp.workspace.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.OutboundUrlGuard;

import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for ML Experiments, Features, Registered Models, and Online Serving.
 */
public final class MlRoutes
{
    private final WorkspaceAuth auth;
    private final MlStore store;
    private final MlService service;

    public MlRoutes(WorkspaceAuth auth, MlStore store, MlService service)
    {
        this.auth = auth;
        this.store = store;
        this.service = service;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/experiments", this::listExperiments);
        app.post("/ws/api/v1/experiments", this::createExperiment);
        app.get("/ws/api/v1/experiments/{id}", this::getExperiment);
        app.put("/ws/api/v1/experiments/{id}", this::updateExperiment);
        app.delete("/ws/api/v1/experiments/{id}", this::deleteExperiment);
        app.post("/ws/api/v1/experiments/{id}/runs", this::logMlRun);

        app.get("/ws/api/v1/features", this::listFeatures);
        app.post("/ws/api/v1/features", this::createFeature);
        app.get("/ws/api/v1/features/{id}", this::getFeature);
        app.put("/ws/api/v1/features/{id}", this::updateFeature);
        app.delete("/ws/api/v1/features/{id}", this::deleteFeature);
        app.post("/ws/api/v1/features/{id}/profile", this::profileFeature);

        app.get("/ws/api/v1/models", this::listModels);
        app.post("/ws/api/v1/models", this::createModel);
        app.get("/ws/api/v1/models/{id}", this::getModel);
        app.put("/ws/api/v1/models/{id}", this::updateModel);
        app.delete("/ws/api/v1/models/{id}", this::deleteModel);
        app.post("/ws/api/v1/models/{id}/versions", this::addModelVersion);
        app.put("/ws/api/v1/models/{id}/versions/{vid}/stage", this::transitionModelStage);

        app.get("/ws/api/v1/serving/endpoints", this::listServingEndpoints);
        app.post("/ws/api/v1/serving/endpoints", this::createServingEndpoint);
        app.delete("/ws/api/v1/serving/endpoints/{id}", this::deleteServingEndpoint);
        app.post("/ws/api/v1/serving/endpoints/{id}/invoke", this::invokeServingEndpoint);
        app.get("/ws/api/v1/serving/endpoints/{id}/logs", this::listServingLogs);
    }

    private void listExperiments(Context ctx) { ctx.json(Map.of("experiments", store.listExperiments(requireUser(auth, ctx).tenant()))); }
    private void createExperiment(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.createExperiment(u.tenant(), u.account(), parseBody(ctx))); }
    private void getExperiment(Context ctx) { ctx.json(store.getExperiment(requireUser(auth, ctx).tenant(), ctx.pathParam("id"))); }
    private void updateExperiment(Context ctx) { ctx.json(store.updateExperiment(requireUser(auth, ctx).tenant(), ctx.pathParam("id"), parseBody(ctx))); }
    private void deleteExperiment(Context ctx) { store.deleteExperiment(requireUser(auth, ctx).tenant(), ctx.pathParam("id")); ctx.status(204); }
    private void logMlRun(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.logMlRun(u.tenant(), u.account(), ctx.pathParam("id"), parseBody(ctx))); }

    private void listFeatures(Context ctx) { ctx.json(Map.of("features", store.listFeatureTables(requireUser(auth, ctx)))); }
    private void createFeature(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.createFeatureTable(u.tenant(), u.account(), parseBody(ctx))); }
    private void getFeature(Context ctx) { ctx.json(store.requireFeature(requireUser(auth, ctx), ctx.pathParam("id"), "VIEWER")); }
    private void updateFeature(Context ctx) { ctx.json(store.updateFeatureTable(requireUser(auth, ctx), ctx.pathParam("id"), parseBody(ctx))); }
    private void deleteFeature(Context ctx) { store.deleteFeatureTable(requireUser(auth, ctx), ctx.pathParam("id")); ctx.status(204); }
    private void profileFeature(Context ctx) { ctx.json(service.profileFeatureTable(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"))); }

    private void listModels(Context ctx) { ctx.json(Map.of("models", store.listModels(requireUser(auth, ctx).tenant()))); }
    private void createModel(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.createModel(u.tenant(), u.account(), parseBody(ctx))); }
    private void getModel(Context ctx) { ctx.json(store.getModel(requireUser(auth, ctx).tenant(), ctx.pathParam("id"))); }
    private void updateModel(Context ctx) { ctx.json(store.updateModel(requireUser(auth, ctx).tenant(), ctx.pathParam("id"), parseBody(ctx))); }
    private void deleteModel(Context ctx) { store.deleteModel(requireUser(auth, ctx).tenant(), ctx.pathParam("id")); ctx.status(204); }
    private void addModelVersion(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.addModelVersion(u.tenant(), u.account(), ctx.pathParam("id"), parseBody(ctx))); }
    private void transitionModelStage(Context ctx) { ctx.json(store.transitionModelVersionStage(requireUser(auth, ctx).tenant(), ctx.pathParam("id"), ctx.pathParam("vid"), parseBody(ctx).path("stage").asText(""))); }

    private void listServingEndpoints(Context ctx) { ctx.json(Map.of("endpoints", store.listServingEndpoints(requireUser(auth, ctx).tenant()))); }
    private void createServingEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        OutboundUrlGuard.validate(body.path("targetUrl").asText(""));
        String authHdr = body.path("authHeader").asText("").trim();
        String enc = authHdr.isEmpty() ? null : auth.encryptSecret(authHdr);
        ctx.status(201).json(store.createServingEndpoint(u.tenant(), u.account(), body, enc));
    }
    private void deleteServingEndpoint(Context ctx) { store.deleteServingEndpoint(requireUser(auth, ctx).tenant(), ctx.pathParam("id")); ctx.status(204); }
    private void invokeServingEndpoint(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        ctx.json(service.invokeServingEndpoint(u, ctx.pathParam("id"), body.has("payload") ? body.get("payload") : body));
    }
    private void listServingLogs(Context ctx) { ctx.json(Map.of("logs", store.listServingLogs(requireUser(auth, ctx).tenant(), ctx.pathParam("id"), intParam(ctx, "limit", 50)))); }
}
