package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.ResourceAclService;
import io.uqp.workspace.support.WorkspaceMetrics;

import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for Analytics: Notebooks, Real JupyterLab/Hub Instances, Dashboards, SQL Alerts, and Genie Controlled NL2SQL.
 */
public final class AnalyticsRoutes
{
    private static final ObjectReader STRICT_GENIE_BODY = WorkspaceJson.MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final WorkspaceAuth auth;
    private final AnalyticsStore store;
    private final AnalyticsService service;
    private final JupyterInstanceClient jupyter;
    private final ResourceAclService acl;
    private final WorkspaceMetrics metrics;

    public AnalyticsRoutes(WorkspaceAuth auth, AnalyticsStore store, AnalyticsService service)
    {
        this(auth, store, service, null, null, null);
    }

    public AnalyticsRoutes(
            WorkspaceAuth auth,
            AnalyticsStore store,
            AnalyticsService service,
            JupyterInstanceClient jupyter,
            ResourceAclService acl,
            WorkspaceMetrics metrics)
    {
        this.auth = auth;
        this.store = store;
        this.service = service;
        this.jupyter = jupyter;
        this.acl = acl == null ? store.acl() : acl;
        this.metrics = metrics;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/notebooks", this::listNotebooks);
        app.post("/ws/api/v1/notebooks", this::createNotebook);
        app.get("/ws/api/v1/notebooks/{id}", this::getNotebook);
        app.put("/ws/api/v1/notebooks/{id}", this::updateNotebook);
        app.delete("/ws/api/v1/notebooks/{id}", this::deleteNotebook);
        app.post("/ws/api/v1/notebooks/{id}/cells/{cellId}/run", this::runNotebookCell);

        /* ---- Real JupyterLab / JupyterHub Compute Instances ---- */
        app.get("/ws/api/v1/jupyter/status", this::jupyterStatus);
        app.post("/ws/api/v1/jupyter/start", this::jupyterStart);
        app.post("/ws/api/v1/jupyter/stop", this::jupyterStop);
        app.post("/ws/api/v1/jupyter/execute", this::jupyterExecute);
        app.get("/ws/api/v1/jupyter/files", this::jupyterFiles);

        app.get("/ws/api/v1/dashboards", this::listDashboards);
        app.post("/ws/api/v1/dashboards", this::createDashboard);
        app.get("/ws/api/v1/dashboards/{id}", this::getDashboard);
        app.put("/ws/api/v1/dashboards/{id}", this::updateDashboard);
        app.delete("/ws/api/v1/dashboards/{id}", this::deleteDashboard);
        app.post("/ws/api/v1/dashboards/{id}/widgets", this::addDashboardWidget);
        app.delete("/ws/api/v1/dashboards/{id}/widgets/{wid}", this::deleteDashboardWidget);
        app.post("/ws/api/v1/dashboards/{id}/widgets/{wid}/run", this::refreshDashboardWidget);
        app.post("/ws/api/v1/dashboards/{id}/refresh", this::refreshDashboard);

        app.get("/ws/api/v1/alerts", this::listAlerts);
        app.post("/ws/api/v1/alerts", this::createAlert);
        app.get("/ws/api/v1/alerts/events", this::listAllAlertEvents);
        app.get("/ws/api/v1/alerts/{id}", this::getAlert);
        app.put("/ws/api/v1/alerts/{id}", this::updateAlert);
        app.delete("/ws/api/v1/alerts/{id}", this::deleteAlert);
        app.post("/ws/api/v1/alerts/{id}/evaluate", this::evaluateAlert);
        app.get("/ws/api/v1/alerts/{id}/events", this::listAlertEvents);

        app.get("/ws/api/v1/genie/spaces", this::listGenieSpaces);
        app.post("/ws/api/v1/genie/spaces", this::createGenieSpace);
        app.get("/ws/api/v1/genie/spaces/{id}", this::getGenieSpace);
        app.put("/ws/api/v1/genie/spaces/{id}", this::updateGenieSpace);
        app.delete("/ws/api/v1/genie/spaces/{id}", this::deleteGenieSpace);
        app.post("/ws/api/v1/genie/spaces/{id}/ask", this::askGenie);
        app.post("/ws/api/v1/genie/spaces/{id}/benchmark", this::benchmarkGenie);
        app.post("/ws/api/v1/genie/spaces/{id}/queries", this::saveGenieQuery);
    }

    private void listNotebooks(Context ctx)
    {
        ctx.json(Map.of("notebooks", store.listNotebooks(requireUser(auth, ctx))));
    }

    private void createNotebook(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.requireVisible(u, "notebook", store.createNotebook(u.tenant(), u.account(), parseBody(ctx))));
    }

    private void getNotebook(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> r = store.getNotebook(u.tenant(), ctx.pathParam("id"));
        ctx.json(store.requireVisible(u, "notebook", r));
    }

    private void updateNotebook(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "notebook", id, "EDITOR");
        ctx.json(store.requireVisible(u, "notebook", store.updateNotebook(u.tenant(), id, parseBody(ctx))));
    }

    private void deleteNotebook(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "notebook", id, "OWNER");
        store.deleteNotebook(u.tenant(), id);
        ctx.status(204);
    }

    private void runNotebookCell(Context ctx)
    {
        ctx.json(service.runNotebookCell(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"), ctx.pathParam("cellId"), parseBody(ctx)));
    }

    private void jupyterStatus(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        if (jupyter == null) {
            ctx.json(Map.of("enabled", false, "healthy", false, "state", "DISABLED"));
            return;
        }
        ctx.json(jupyter.status(u.tenant(), u.account()));
    }

    private void jupyterStart(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        requireJupyter();
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> res = jupyter.startInstance(u.tenant(), u.account());
            if (metrics != null) metrics.recordBackend("jupyter", "success", System.currentTimeMillis() - t0);
            ctx.json(res);
        }
        catch (RuntimeException e) {
            if (metrics != null) metrics.recordBackend("jupyter", "error", System.currentTimeMillis() - t0);
            throw e;
        }
    }

    private void jupyterStop(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        requireJupyter();
        String kernelId = parseBody(ctx).path("kernelId").asText("");
        ctx.json(jupyter.stopInstance(u.tenant(), u.account(), kernelId));
    }

    private void jupyterExecute(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        requireJupyter();
        JsonNode body = parseBody(ctx);
        String code = body.path("code").asText("");
        String kernelId = body.path("kernelId").asText("");
        long timeoutMs = body.path("timeoutMs").asLong(45_000L);
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> res = jupyter.executeCode(u.tenant(), u.account(), kernelId, code, timeoutMs);
            if (metrics != null) metrics.recordBackend("jupyter", "SUCCEEDED".equals(res.get("status")) ? "success" : "error", System.currentTimeMillis() - t0);
            ctx.json(res);
        }
        catch (RuntimeException e) {
            if (metrics != null) metrics.recordBackend("jupyter", "error", System.currentTimeMillis() - t0);
            throw e;
        }
    }

    private void jupyterFiles(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        if (jupyter == null || !jupyter.isEnabled()) {
            ctx.json(Map.of("files", java.util.List.of()));
            return;
        }
        ctx.json(Map.of("files", jupyter.listFiles(u.account(), ctx.queryParam("path"))));
    }

    private void requireJupyter()
    {
        if (jupyter == null || !jupyter.isEnabled()) {
            throw new WorkspaceApiException(503, "JUPYTER_NOT_CONFIGURED", "未配置真实 Jupyter 实例服务");
        }
    }

    private void listDashboards(Context ctx)
    {
        ctx.json(Map.of("dashboards", store.listDashboards(requireUser(auth, ctx))));
    }

    private void createDashboard(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.requireVisible(u, "dashboard", store.createDashboard(u.tenant(), u.account(), parseBody(ctx))));
    }

    private void getDashboard(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> r = store.getDashboard(u.tenant(), ctx.pathParam("id"));
        ctx.json(store.requireVisible(u, "dashboard", r));
    }

    private void updateDashboard(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "dashboard", id, "EDITOR");
        ctx.json(store.requireVisible(u, "dashboard", store.updateDashboard(u.tenant(), id, parseBody(ctx))));
    }

    private void deleteDashboard(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "dashboard", id, "OWNER");
        store.deleteDashboard(u.tenant(), id);
        ctx.status(204);
    }

    private void addDashboardWidget(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "dashboard", id, "EDITOR");
        ctx.status(201).json(store.requireVisible(u, "dashboard", store.addDashboardWidget(u.tenant(), id, parseBody(ctx))));
    }

    private void deleteDashboardWidget(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "dashboard", id, "EDITOR");
        store.deleteDashboardWidget(u.tenant(), id, ctx.pathParam("wid"));
        ctx.status(204);
    }

    private void refreshDashboardWidget(Context ctx)
    {
        ctx.json(service.refreshDashboardWidget(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"), ctx.pathParam("wid")));
    }

    private void refreshDashboard(Context ctx)
    {
        ctx.json(service.refreshAllDashboardWidgets(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id")));
    }

    private void listAlerts(Context ctx)
    {
        ctx.json(Map.of("alerts", store.listAlerts(requireUser(auth, ctx))));
    }

    private void createAlert(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        if (!body.path("webhookUrl").asText("").isBlank()) OutboundUrlGuard.validate(body.path("webhookUrl").asText(""));
        ctx.status(201).json(store.requireVisible(u, "alert", store.createAlert(u.tenant(), u.account(), body)));
    }

    private void getAlert(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> r = store.getAlert(u.tenant(), ctx.pathParam("id"));
        ctx.json(store.requireVisible(u, "alert", r));
    }

    private void updateAlert(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "alert", id, "EDITOR");
        JsonNode body = parseBody(ctx);
        if (body.has("webhookUrl") && !body.path("webhookUrl").asText("").isBlank()) OutboundUrlGuard.validate(body.path("webhookUrl").asText(""));
        ctx.json(store.requireVisible(u, "alert", store.updateAlert(u.tenant(), id, body)));
    }

    private void deleteAlert(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "alert", id, "OWNER");
        store.deleteAlert(u.tenant(), id);
        ctx.status(204);
    }

    private void evaluateAlert(Context ctx)
    {
        ctx.json(service.evaluateAlert(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id")));
    }

    private void listAlertEvents(Context ctx)
    {
        ctx.json(Map.of("events", store.listAlertEvents(requireUser(auth, ctx), ctx.pathParam("id"), intParam(ctx, "limit", 50))));
    }

    private void listAllAlertEvents(Context ctx)
    {
        ctx.json(Map.of("events", store.listAlertEvents(requireUser(auth, ctx), null, intParam(ctx, "limit", 100))));
    }

    private void listGenieSpaces(Context ctx)
    {
        ctx.json(Map.of("spaces", store.listGenieSpaces(requireUser(auth, ctx))));
    }

    private void createGenieSpace(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.requireVisible(u, "genie", store.createGenieSpace(u.tenant(), u.account(), parseBody(ctx))));
    }

    private void getGenieSpace(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> r = store.getGenieSpace(u.tenant(), ctx.pathParam("id"));
        ctx.json(store.requireVisible(u, "genie", r));
    }

    private void updateGenieSpace(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "genie", id, "EDITOR");
        ctx.json(store.requireVisible(u, "genie", store.updateGenieSpace(u.tenant(), id, parseBody(ctx))));
    }

    private void deleteGenieSpace(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        acl.requireAccess(u, "genie", id, "OWNER");
        store.deleteGenieSpace(u.tenant(), id);
        ctx.status(204);
    }

    private void askGenie(Context ctx)
    {
        ctx.json(service.askGenie(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"), parseBody(ctx)));
    }

    private void benchmarkGenie(Context ctx)
    {
        AuthenticatedUser user = requireUser(auth, ctx);
        var body = strictGenieBody(ctx, "INVALID_GENIE_BENCHMARK");
        ctx.json(service.benchmarkGenie(user, clientIp(ctx), ctx.pathParam("id"), body));
    }

    private void saveGenieQuery(Context ctx)
    {
        AuthenticatedUser user = requireUser(auth, ctx);
        var body = strictGenieBody(ctx, "INVALID_GENIE_QUERY");
        var result = service.saveGenieQuery(user, clientIp(ctx), ctx.pathParam("id"), body);
        ctx.status(Boolean.TRUE.equals(result.get("created")) ? 201 : 200).json(result);
    }

    private static JsonNode strictGenieBody(Context ctx, String errorCode)
    {
        ctx.header("Cache-Control", "no-store");
        try {
            // Reject duplicate identity fields and additional JSON values before projecting the question.
            return STRICT_GENIE_BODY.readValue(ctx.body());
        }
        catch (JsonProcessingException malformed) {
            throw WorkspaceApiException.badRequest(errorCode, "请提供一个字段不重复的问数请求");
        }
    }
}
