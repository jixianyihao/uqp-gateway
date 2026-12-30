package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitReleaseService;
import org.jdbi.v3.core.Jdbi;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static io.uqp.workspace.support.RouteSupport.requireUser;

/** Browser history and machine callbacks share the same ledger but never an authentication path. */
public final class EtlRunnerRoutes
{
    private static final String BASE = "/ws/api/v1/internal/etl/";
    private static final Set<String> SCHEDULE_FIELDS = Set.of("tenant", "jobId", "approvalId", "payloadSha256",
            "servicePrincipalClientId", "sourceRunId");
    private static final Set<String> RESOLVE_FIELDS = Set.of("tenant", "jobId", "approvalId", "payloadSha256",
            "servicePrincipalClientId", "taskKey", "sourceRunId", "runnerRunId");

    private final WorkspaceAuth auth;
    private final Supplier<GitReleaseService> git;
    private final QualityObservationStore quality;
    private final RunnerCredentials credentials;
    private final Jdbi db;
    private final String hostedDag;
    private final JobNotificationDispatcher notifier;

    public EtlRunnerRoutes(WorkspaceAuth auth, Jdbi db, Supplier<GitReleaseService> git, String credentialConfig)
    {
        this(auth, db, git, credentialConfig, "");
    }

    public EtlRunnerRoutes(WorkspaceAuth auth, Jdbi db, Supplier<GitReleaseService> git, String credentialConfig, String hostedDag)
    {
        this(auth, db, git, new RunnerCredentials(credentialConfig), hostedDag, null);
    }

    public EtlRunnerRoutes(WorkspaceAuth auth, Jdbi db, Supplier<GitReleaseService> git, RunnerCredentials credentials, String hostedDag)
    {
        this(auth, db, git, credentials, hostedDag, null);
    }

    public EtlRunnerRoutes(WorkspaceAuth auth, Jdbi db, Supplier<GitReleaseService> git, RunnerCredentials credentials,
            String hostedDag, JobNotificationDispatcher notifier)
    {
        this.auth = auth;
        this.db = db;
        this.git = git;
        this.hostedDag = hostedDag;
        this.quality = new QualityObservationStore(db);
        this.credentials = credentials;
        this.notifier = notifier;
    }

    boolean configured(String tenant, String client)
    {
        return credentials.configured(tenant, client);
    }

    public HostedRunSync startHostedSync(AirflowClient airflow)
    {
        return startHostedSync(airflow, null);
    }

    public HostedRunSync startHostedSync(AirflowClient airflow, JobNotificationDispatcher notifier)
    {
        if (hostedDag == null || hostedDag.isBlank() || git.get() != null || credentials.principals().isEmpty()) return null;
        var sync = new HostedRunSync(db, airflow, credentials, notifier);
        sync.start();
        return sync;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/jobs/{id}/quality", ctx -> {
            var user = requireUser(auth, ctx);
            String limit = ctx.queryParam("limit");
            if (limit != null && !Set.of("10", "30", "100").contains(limit)) {
                throw WorkspaceApiException.badRequest("INVALID_QUALITY_LIMIT", "请选择最近 10、30 或 100 次运行");
            }
            ctx.json(quality.history(user, ctx.pathParam("id"), limit == null ? 30 : Integer.parseInt(limit)));
        });
        app.post(BASE + "hosted/releases", ctx -> {
            ctx.header("Cache-Control", "no-store");
            var body = credentials.authenticate(ctx);
            // Authentication has already checked both text fields against this credential's scope.
            if (body.size() != 2) {
                throw WorkspaceApiException.badRequest("INVALID_HOSTED_REQUEST", "仅接受租户和执行主体标识");
            }
            if (hostedDag == null || hostedDag.isBlank() || git.get() != null) {
                throw new WorkspaceApiException(503, "HOSTED_RELEASES_UNAVAILABLE", "未启用共享执行器托管发布");
            }
            var releases = EngineeringStore.hostedReleases(db, body.get("tenant").textValue(),
                    body.get("servicePrincipalClientId").textValue(), hostedDag);
            String payloadJson = io.uqp.workspace.WorkspaceJson.write(Map.of("releases", releases));
            String etag = "\"" + ApprovalStore.sha256Hex(payloadJson).substring(0, 32) + "\"";
            ctx.header("ETag", etag);
            String ifNoneMatch = ctx.header("If-None-Match");
            if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
                ctx.status(304);
                return;
            }
            ctx.contentType("application/json; charset=utf-8").result(payloadJson);
        });
        app.post(BASE + "events", ctx -> {
            ctx.header("Cache-Control", "no-store");
            var body = credentials.authenticate(ctx);
            String tenant = body.path("tenant").textValue();
            String dagId = body.path("dagId").asText("").trim();
            String dagRunId = body.path("dagRunId").asText("").trim();
            String eventType = body.path("eventType").asText("DAG_RUN").trim();
            String runType = body.path("runType").asText("").trim();
            String state = body.path("state").asText("").trim();
            if (!AirflowClient.isValidDagId(dagId) || dagRunId.isBlank() || dagRunId.length() > 250 || state.isBlank()) {
                throw WorkspaceApiException.badRequest("INVALID_ETL_EVENT", "请提供有效的 Airflow 生命周期事件字段");
            }
            java.time.Instant start = parseOptionalInstant(body.path("startDate").asText(""));
            java.time.Instant end = parseOptionalInstant(body.path("endDate").asText(""));
            java.time.Instant intervalEnd = parseOptionalInstant(body.path("dataIntervalEnd").asText(""));
            if (intervalEnd == null) {
                intervalEnd = parseOptionalInstant(body.path("logicalDate").asText(""));
            }
            ctx.json(HostedRunSync.ingestListenerEvent(
                    db, notifier, tenant, body.path("servicePrincipalClientId").asText(""),
                    dagId, dagRunId, eventType, runType, state,
                    body.path("taskId").asText(""),
                    body.path("tryNumber").asInt(1),
                    body.path("durationSec").asDouble(0.0),
                    start, end, intervalEnd));
        });
        app.post(BASE + "scheduled/runs", ctx -> {
            var body = credentials.authenticate(ctx);
            if (body.size() != SCHEDULE_FIELDS.size() || SCHEDULE_FIELDS.stream()
                    .anyMatch(name -> !body.path(name).isTextual() || body.get(name).textValue().isBlank())
                    || !body.path("payloadSha256").asText("").matches("[0-9a-f]{64}")) {
                throw WorkspaceApiException.badRequest("INVALID_SCHEDULED_RUN", "请提供完整的周期运行与发布标识");
            }
            var releases = git.get();
            if (releases == null) throw new WorkspaceApiException(503, "SCHEDULE_UNAVAILABLE", "未配置 Git 发布服务");
            var id = releases.recordScheduledRun(body.get("tenant").textValue(), body.get("jobId").textValue(),
                    body.get("approvalId").textValue(), body.get("payloadSha256").textValue(),
                    body.get("sourceRunId").textValue(), body.get("servicePrincipalClientId").textValue());
            ctx.json(Map.of("runId", id));
        });
        app.post(BASE + "repair/decision", ctx -> {
            var identity = credentials.authenticate(ctx);
            var result = db.inTransaction(h -> RepairGuard.decision(h, identity));
            ctx.json(result);
        });
        app.post(BASE + "quality/resolve", ctx -> ctx.json(resolve(credentials.authenticate(ctx))));
        app.post(BASE + "quality/observations", ctx -> {
            var receipt = quality.record(credentials.authenticate(ctx));
            ctx.status(Boolean.TRUE.equals(receipt.get("created")) ? 201 : 200).json(receipt);
        });
    }

    private Map<String, Object> resolve(JsonNode body)
    {
        String source = body.path("sourceRunId").asText("");
        String tenant = body.path("tenant").asText("");
        String job = body.path("jobId").asText("");
        String key = body.path("taskKey").asText("");
        if (body.size() != RESOLVE_FIELDS.size() || !JobGraph.validKey(key)
                || RESOLVE_FIELDS.stream().anyMatch(name -> !body.path(name).isTextual() || body.get(name).textValue().isBlank())) {
            throw WorkspaceApiException.badRequest("INVALID_QUALITY_REQUEST", "请提供有效的质量检查运行标识");
        }
        String nodeId = EtlRelease.gitDagId(tenant, job) + ":" + source + ":node_" + key;
        if (!("uqp_" + ApprovalStore.sha256Hex(nodeId)).equals(body.get("runnerRunId").textValue())) {
            throw WorkspaceApiException.forbidden("QUALITY_RUNNER_MISMATCH", "执行节点与原运行不匹配");
        }
        String runId;
        if (source.matches("uqp_run-(?:fix-)?[0-9a-f]{12}")) {
            runId = source.substring(4);
        }
        else if ((source.startsWith("scheduled__") || source.startsWith("asset_triggered__")) && git.get() != null) {
            runId = git.get().registerScheduledRun(tenant, job, body.get("approvalId").textValue(),
                    body.get("payloadSha256").textValue(), source, body.get("servicePrincipalClientId").textValue());
        }
        else throw WorkspaceApiException.badRequest("INVALID_QUALITY_SOURCE", "无法确认调度运行来源");
        ObjectNode identity = body.deepCopy();
        identity.remove("sourceRunId");
        identity.remove("runnerRunId");
        identity.put("runId", runId);
        JsonNode task = quality.resolveTask(identity);
        var rule = task.get("quality");
        return Map.of("runId", runId, "ruleKey", rule.get("ruleKey").textValue(),
                "ruleSha256", rule.get("ruleSha256").textValue(), "policy", rule.get("policy").textValue(),
                "countSql", QualityBinding.countSql(task), "engine", task.get("engine").textValue(),
                "cid", task.path("cid").asText(""), "catalog", task.path("catalog").asText(""), "schema", task.path("schema").asText(""));
    }

    private static java.time.Instant parseOptionalInstant(String text)
    {
        if (text == null || text.isBlank()) return null;
        try {
            return java.time.Instant.parse(text.trim());
        }
        catch (java.time.format.DateTimeParseException ignored) {
            return null;
        }
    }
}
