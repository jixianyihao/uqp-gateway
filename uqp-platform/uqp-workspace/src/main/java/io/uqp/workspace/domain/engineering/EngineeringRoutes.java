package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.JobAccess;
import io.uqp.workspace.support.PrepSqlCompiler;

import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for Jobs, Runs, Apache Airflow scheduling, Direct Spark Connect ETL, Visual Data Prep, and Data Ingestion.
 */
public final class EngineeringRoutes
{
    private final WorkspaceAuth auth;
    private final EngineeringStore store;
    private final EngineeringService service;

    public EngineeringRoutes(WorkspaceAuth auth, EngineeringStore store, EngineeringService service)
    {
        this.auth = auth;
        this.store = store;
        this.service = service;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/query-schedules", ctx ->
                ctx.json(Map.of("queryIds", store.scheduledQueryIds(requireUser(auth, ctx)))));
        app.get("/ws/api/v1/queries/{queryId}/schedules", ctx ->
                ctx.json(Map.of("jobs", store.querySchedules(requireUser(auth, ctx), ctx.pathParam("queryId")))));
        app.post("/ws/api/v1/queries/{queryId}/schedules", ctx ->
                ctx.status(201).json(store.createQuerySchedule(requireUser(auth, ctx), ctx.pathParam("queryId"), parseBody(ctx))));
        app.put("/ws/api/v1/queries/{queryId}/schedules/{jobId}", ctx ->
                ctx.json(store.updateQuerySchedule(requireUser(auth, ctx), ctx.pathParam("queryId"), ctx.pathParam("jobId"), parseBody(ctx))));

        app.get("/ws/api/v1/jobs", this::listJobs);
        app.post("/ws/api/v1/jobs", this::createJob);
        app.get("/ws/api/v1/jobs/{id}", this::getJob);
        app.put("/ws/api/v1/jobs/{id}", this::updateJob);
        app.delete("/ws/api/v1/jobs/{id}", this::deleteJob);
        app.post("/ws/api/v1/jobs/{id}/run", this::runJob);
        app.get("/ws/api/v1/jobs/{id}/runs", this::listJobRuns);
        app.get("/ws/api/v1/runs", this::listAllRuns);
        app.get("/ws/api/v1/runs/{runId}", this::getRun);
        app.get("/ws/api/v1/runs/{runId}/airflow-logs", this::getRunAirflowLogs);

        /* ---- Real Apache Airflow Scheduler Control ---- */
        app.get("/ws/api/v1/airflow/status", this::airflowStatus);
        app.get("/ws/api/v1/airflow/dags", this::listAirflowDags);
        app.post("/ws/api/v1/airflow/dags/{dagId}/pause", this::pauseAirflowDag);

        /* ---- Direct Spark Connect ETL Channel (3-Layer AuthN/AuthZ) ---- */
        app.get("/ws/api/v1/spark/status", this::sparkStatus);
        app.post("/ws/api/v1/spark/execute", this::executeSparkSql);

        app.get("/ws/api/v1/prep-flows", this::listPrepFlows);
        app.post("/ws/api/v1/prep-flows", this::createPrepFlow);
        app.post("/ws/api/v1/prep-flows/compile", this::compilePrepFlow);
        app.post("/ws/api/v1/prep-flows/preview", this::previewPrepFlow);
        app.get("/ws/api/v1/prep-flows/{id}", this::getPrepFlow);
        app.put("/ws/api/v1/prep-flows/{id}", this::updatePrepFlow);
        app.delete("/ws/api/v1/prep-flows/{id}", this::deletePrepFlow);

        app.get("/ws/api/v1/ingestion/pipelines", this::listIngestionPipelines);
        app.post("/ws/api/v1/ingestion/pipelines", this::createIngestionPipeline);
        app.post("/ws/api/v1/ingestion/pipelines/{id}/probe", this::probeIngestionPipeline);
        app.post("/ws/api/v1/ingestion/pipelines/{id}/trigger", this::triggerIngestionPipeline);
        app.delete("/ws/api/v1/ingestion/pipelines/{id}", this::deleteIngestionPipeline);
    }

    private void listJobs(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("jobs", store.listJobs(u)));
    }

    private void createJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.createJob(u, parseBody(ctx)));
    }

    private void getJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(store.getJob(u, ctx.pathParam("id"), JobAccess.Action.VIEW));
    }

    private void updateJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        ctx.json(store.updateJob(u, id, parseBody(ctx)));
    }

    private void deleteJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        store.deleteJob(u, id);
        ctx.status(204);
    }

    private void runJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        String trigger = parseBody(ctx).path("triggerType").asText("MANUAL");
        ctx.json(service.runJob(u, clientIp(ctx), id, trigger, ctx.cookie(WorkspaceAuth.COOKIE_NAME)));
    }

    private void getRunAirflowLogs(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.header("Cache-Control", "no-store");
        ctx.json(service.getRunAirflowLogs(u, ctx.pathParam("runId")));
    }

    private void airflowStatus(Context ctx)
    {
        requireUser(auth, ctx);
        ctx.json(service.airflowStatus());
    }

    private void listAirflowDags(Context ctx)
    {
        ctx.json(Map.of("dags", service.listAirflowDags(requireUser(auth, ctx))));
    }

    private void pauseAirflowDag(Context ctx)
    {
        AuthenticatedUser user = requireUser(auth, ctx);
        ctx.json(service.setAirflowDagPaused(user, ctx.pathParam("dagId"), parseBody(ctx).path("paused")));
    }

    private void sparkStatus(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.sparkStatus(u));
    }

    private void executeSparkSql(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.executeSparkSql(u, clientIp(ctx), parseBody(ctx)));
    }

    private void listJobRuns(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("runs", store.listJobRuns(u, ctx.pathParam("id"), intParam(ctx, "limit", 50))));
    }

    private void listAllRuns(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("runs", store.listJobRuns(u, ctx.queryParam("jobId"), intParam(ctx, "limit", 100))));
    }

    private void getRun(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(store.getJobRun(u, ctx.pathParam("runId")));
    }

    private void listPrepFlows(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("flows", store.listPrepFlows(u)));
    }

    private void getPrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(store.requirePrepFlow(u, ctx.pathParam("id"), "VIEWER"));
    }

    private void createPrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        String compiled = body.path("sourceTable").asText("").isBlank() ? ""
                : PrepSqlCompiler.compile(
                        body.path("sourceEngine").asText("TRINO"),
                        body.path("sourceCatalog").asText(""),
                        body.path("sourceSchema").asText(""),
                        body.path("sourceTable").asText(""),
                        body.get("steps"));
        ctx.status(201).json(store.createPrepFlow(u.tenant(), u.account(), body, compiled));
    }

    private void updatePrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        Map<String, Object> existing = store.requirePrepFlow(u, id, "EDITOR");
        JsonNode body = parseBody(ctx);
        String compiled = null;
        if (body.has("steps") || body.has("sourceTable")) {
            String eng = body.has("sourceEngine") ? body.path("sourceEngine").asText("TRINO") : String.valueOf(existing.get("sourceEngine"));
            String cat = body.has("sourceCatalog") ? body.path("sourceCatalog").asText("") : String.valueOf(existing.get("sourceCatalog"));
            String sch = body.has("sourceSchema") ? body.path("sourceSchema").asText("") : String.valueOf(existing.get("sourceSchema"));
            String tbl = body.has("sourceTable") ? body.path("sourceTable").asText("") : String.valueOf(existing.get("sourceTable"));
            JsonNode steps = body.has("steps") ? body.get("steps") : WorkspaceJson.MAPPER.valueToTree(existing.get("steps"));
            if (!tbl.isBlank()) {
                compiled = PrepSqlCompiler.compile(eng, cat, sch, tbl, steps);
            }
        }
        ctx.json(store.updatePrepFlow(u, id, body, compiled));
    }

    private void deletePrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deletePrepFlow(u, ctx.pathParam("id"));
        ctx.status(204);
    }

    private void compilePrepFlow(Context ctx)
    {
        requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        String sql = PrepSqlCompiler.compile(
                body.path("sourceEngine").asText("TRINO"),
                body.path("sourceCatalog").asText(""),
                body.path("sourceSchema").asText(""),
                body.path("sourceTable").asText(""),
                body.get("steps"));
        ctx.json(Map.of("compiledSql", sql));
    }

    private void previewPrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.previewPrepFlow(u, clientIp(ctx), parseBody(ctx)));
    }

    private void listIngestionPipelines(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("pipelines", store.listIngestionPipelines(u)));
    }

    private void createIngestionPipeline(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(store.createIngestionPipeline(u.tenant(), u.account(), parseBody(ctx)));
    }

    private void probeIngestionPipeline(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.probeIngestionPipeline(u, clientIp(ctx), ctx.pathParam("id")));
    }

    private void triggerIngestionPipeline(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.triggerApprovedPipeline(u, clientIp(ctx), ctx.pathParam("id")));
    }

    private void deleteIngestionPipeline(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deleteIngestionPipeline(u, ctx.pathParam("id"));
        ctx.status(204);
    }
}
