package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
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
    private final RepairService repairs;

    public EngineeringRoutes(WorkspaceAuth auth, EngineeringStore store, EngineeringService service)
    {
        this(auth, store, service, null);
    }

    public EngineeringRoutes(WorkspaceAuth auth, EngineeringStore store, EngineeringService service, EtlRunnerRoutes runner)
    {
        this.repairs = new RepairService(store, service, runner);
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
        app.post("/ws/api/v1/jobs/bind-airflow-dag", this::bindExternalAirflowDag);
        app.get("/ws/api/v1/jobs/{id}", this::getJob);
        app.put("/ws/api/v1/jobs/{id}", this::updateJob);
        app.delete("/ws/api/v1/jobs/{id}", this::deleteJob);
        app.post("/ws/api/v1/jobs/{id}/clone", this::cloneJob);
        app.post("/ws/api/v1/jobs/{id}/sync-external-dag", this::syncExternalAirflowDag);
        app.post("/ws/api/v1/jobs/{id}/pause", this::pauseJob);
        app.get("/ws/api/v1/jobs/{id}/code", this::exportJobCode);
        app.post("/ws/api/v1/jobs/{id}/test-notification", this::testJobNotification);
        app.post("/ws/api/v1/jobs/{id}/run", this::runJob);
        app.get("/ws/api/v1/pipelines", this::listUnifiedPipelines);
        app.get("/ws/api/v1/jobs/{id}/runs", this::listJobRuns);
        app.post("/ws/api/v1/jobs/{id}/backfills/preview", ctx ->
                ctx.json(service.backfill(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"), parseBody(ctx), true)));
        app.post("/ws/api/v1/jobs/{id}/backfills", ctx ->
                ctx.json(service.backfill(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"), parseBody(ctx), false)));
        app.get("/ws/api/v1/jobs/{id}/backfills", ctx ->
                ctx.json(Map.of("batches", service.listBackfills(requireUser(auth, ctx), ctx.pathParam("id")))));
        app.post("/ws/api/v1/jobs/{id}/backfills/{backfillId}/control", ctx ->
                ctx.json(service.controlBackfill(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"),
                        ctx.pathParam("backfillId"), parseBody(ctx))));
        app.get("/ws/api/v1/runs", this::listAllRuns);
        app.get("/ws/api/v1/runs/{runId}", this::getRun);
        app.post("/ws/api/v1/runs/{runId}/repair-preview", ctx ->
                ctx.json(repairs.preview(requireUser(auth, ctx), ctx.pathParam("runId"), parseBody(ctx))));
        app.post("/ws/api/v1/runs/{runId}/repair", ctx -> {
            var result = repairs.confirm(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("runId"), parseBody(ctx));
            ctx.status(Boolean.TRUE.equals(result.get("created")) ? 201 : 200).json(result);
        });
        app.get("/ws/api/v1/runs/{runId}/timeline", ctx ->
                ctx.json(service.getRunTimeline(requireUser(auth, ctx), ctx.pathParam("runId"))));
        app.get("/ws/api/v1/runs/{runId}/airflow-logs", this::getRunAirflowLogs);

        /* ---- Real Apache Airflow Scheduler Control ---- */
        app.get("/ws/api/v1/airflow/status", this::airflowStatus);
        app.get("/ws/api/v1/airflow/dags", this::listAirflowDags);
        app.get("/ws/api/v1/airflow/external-dags", this::listExternalAirflowDags);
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
        app.post("/ws/api/v1/ingestion/pipelines/{id}/sync-status", this::syncIngestionPipelineStatus);
        app.get("/ws/api/v1/ingestion/pipelines/{id}/code", this::exportPipelineCode);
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

    private void cloneJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        String customName = body.path("name").asText("");
        ctx.status(201).json(store.cloneJob(u, ctx.pathParam("id"), customName));
    }

    private void exportJobCode(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> job = store.getJob(u, ctx.pathParam("id"), JobAccess.Action.EDIT);
        ctx.json(JobCodeExporter.export(job, ctx.queryParam("format")));
    }

    private void listUnifiedPipelines(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("pipelines", store.listUnifiedPipelines(u)));
    }

    private void testJobNotification(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.testJobNotification(u, clientIp(ctx), ctx.pathParam("id")));
    }

    private void runJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        String id = ctx.pathParam("id");
        var body = parseBody(ctx);
        String trigger = body.path("triggerType").asText("MANUAL");
        var date = body.has("businessDate") ? JobBusinessDate.parse(body.path("businessDate").asText("")) : null;
        ctx.json(service.runJob(u, clientIp(ctx), id, trigger, date, body.get("parameters")));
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

    private void listExternalAirflowDags(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("dags", service.listExternalAirflowDags(u, ctx.queryParam("search"), intParam(ctx, "limit", 100))));
    }

    private void bindExternalAirflowDag(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(service.bindExternalAirflowDag(u, clientIp(ctx), parseBody(ctx)));
    }

    private void syncExternalAirflowDag(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.syncExternalAirflowDag(u, ctx.pathParam("id")));
    }

    private void pauseJob(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.setJobPaused(u, clientIp(ctx), ctx.pathParam("id"), parseBody(ctx)));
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
        ctx.status(201).json(store.createPrepFlow(u, parseBody(ctx)));
    }

    private void updatePrepFlow(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(store.updatePrepFlow(u, ctx.pathParam("id"), parseBody(ctx)));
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
        var purpose = PrepSqlCompiler.purpose(body);
        var plan = PrepSqlCompiler.plan(body, purpose);
        ctx.json(Map.of("compiledSql", plan.sql(), "purpose", purpose.name(), "qualityChecks", plan.qualityChecks()));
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

    private void syncIngestionPipelineStatus(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.syncIngestionPipelineStatus(u, ctx.pathParam("id")));
    }

    private void exportPipelineCode(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        Map<String, Object> pipeline = store.requirePipeline(u, ctx.pathParam("id"), "VIEWER");
        ctx.json(JobCodeExporter.exportPipeline(pipeline, ctx.queryParam("format")));
    }

    private void deleteIngestionPipeline(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        store.deleteIngestionPipeline(u, ctx.pathParam("id"));
        ctx.status(204);
    }
}
