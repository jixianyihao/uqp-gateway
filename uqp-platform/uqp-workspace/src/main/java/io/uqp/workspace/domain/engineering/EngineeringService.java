package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.PrepSqlCompiler;
import io.uqp.workspace.support.RouteSupport;
import io.uqp.workspace.support.SqlSafetyGuard;
import io.uqp.workspace.support.WorkspaceMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/**
 * Execution service for Data Engineering: multi-task Job execution (delegated to Apache Airflow when configured,
 * with Trino Analytics + Direct Spark Connect ETL), Visual Data Prep preview, and Ingestion probing.
 */
public final class EngineeringService
{
    private static final Logger log = LoggerFactory.getLogger(EngineeringService.class);
    private final EngineeringStore store;
    private final WorkspaceStore workspaceStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final AirflowClient airflow;
    private final SparkEtlClient sparkEtl;
    private final WorkspaceMetrics metrics;
    private final String demoCallbackUrl;
    private volatile ApprovalService approvalService;
    private volatile PrincipalStore principalStore;

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge)
    {
        this(store, workspaceStore, auth, bridge, null, null, null, "");
    }

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            AirflowClient airflow,
            SparkEtlClient sparkEtl,
            WorkspaceMetrics metrics,
            String demoCallbackUrl)
    {
        this.store = store;
        this.workspaceStore = workspaceStore;
        this.auth = auth;
        this.bridge = bridge;
        this.airflow = airflow;
        this.sparkEtl = sparkEtl;
        this.metrics = metrics;
        this.demoCallbackUrl = demoCallbackUrl == null ? "" : demoCallbackUrl.strip().replaceAll("/+$", "");
    }

    public void setGovernance(ApprovalService approvalService, PrincipalStore principalStore)
    {
        this.approvalService = approvalService;
        this.principalStore = principalStore;
    }

    public Map<String, Object> airflowStatus()
    {
        if (airflow == null) {
            return Map.of("enabled", false, "healthy", false, "message", "未配置 Apache Airflow 调度器");
        }
        return airflow.status();
    }

    private static void requireAirflowAdmin(AuthenticatedUser user)
    {
        if (!user.identity().platformAdmin()) {
            throw WorkspaceApiException.forbidden("AIRFLOW_ADMIN_REQUIRED", "仅平台管理员可管理共享 Airflow DAG");
        }
    }

    public List<Map<String, Object>> listAirflowDags(AuthenticatedUser user)
    {
        requireAirflowAdmin(user);
        return airflow == null ? List.of() : airflow.listDags();
    }

    public Map<String, Object> setAirflowDagPaused(AuthenticatedUser user, String dagId, JsonNode paused)
    {
        requireAirflowAdmin(user);
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        if (!airflow.defaultDagId().equals(dagId)) {
            throw WorkspaceApiException.forbidden("AIRFLOW_DAG_NOT_ALLOWED", "仅可管理已配置的 Airflow DAG");
        }
        if (!paused.isBoolean()) {
            throw WorkspaceApiException.badRequest("INVALID_PAUSED", "paused 必须是布尔值 true 或 false");
        }
        try {
            airflow.setPaused(paused.booleanValue());
        }
        catch (WorkspaceApiException e) {
            log.warn("Airflow DAG change unconfirmed: actor={}, dag={}, paused={}, code={}",
                    user.account(), dagId, paused.booleanValue(), e.code());
            throw e;
        }
        log.info("Airflow DAG change confirmed: actor={}, dag={}, paused={}", user.account(), dagId, paused.booleanValue());
        return Map.of("dagId", dagId, "isPaused", paused.booleanValue());
    }

    public Map<String, Object> sparkStatus(AuthenticatedUser user)
    {
        if (sparkEtl == null) {
            return Map.of("enabled", false, "healthy", false, "tenantSparkQuota", user.identity().sparkQuota());
        }
        return sparkEtl.status(user);
    }

    public Map<String, Object> executeSparkSql(AuthenticatedUser user, String clientIp, JsonNode body)
    {
        if (sparkEtl == null || !sparkEtl.isEnabled()) {
            throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置直连 Spark Connect 服务");
        }
        String sql = body.path("sql").asText("");
        String schema = body.path("schema").asText("default");
        boolean readOnly = body.path("readOnly").asBoolean(false);
        if (!readOnly && approvalService != null) {
            approvalService.enforceDdlGate(sql, schema);
        }
        int maxRows = body.path("limit").asInt(500);
        int timeoutSec = body.path("timeoutSec").asInt(180);
        long t0Ns = System.nanoTime();
        try {
            Map<String, Object> res = sparkEtl.executeSql(user, sql, schema, readOnly, maxRows, timeoutSec,
                    (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "spark", id, clientIp, detail));
            if (metrics != null) {
                metrics.recordBackend("spark", "success", Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L));
            }
            workspaceStore.audit(user.tenant(), user.account(), "SPARK_ETL_EXEC", "spark", String.valueOf(res.get("id")), clientIp,
                    Map.of("schema", schema, "readOnly", readOnly,
                            "tables", res.getOrDefault("authorizedTables", List.of())));
            return res;
        }
        catch (RuntimeException e) {
            if (metrics != null) {
                metrics.recordBackend("spark", "error", Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L));
            }
            throw e;
        }
    }

    public Map<String, Object> runJob(AuthenticatedUser user, String clientIp, String jobId, String triggerType)
    {
        return runJob(user, clientIp, jobId, triggerType, null);
    }

    public Map<String, Object> runJob(AuthenticatedUser user, String clientIp, String jobId, String triggerType, String sessionCookie)
    {
        String normalizedTrigger = nonBlank(triggerType, "MANUAL");
        boolean airflowEnabled = airflow != null && airflow.isEnabled();
        boolean gitMode = approvalService != null && approvalService.gitReleases() != null;
        if ((gitMode || airflowEnabled) && "SYNC_LOCAL".equalsIgnoreCase(normalizedTrigger)) {
            throw WorkspaceApiException.badRequest("INVALID_TRIGGER", "已启用 Airflow，作业不能指定本地直连执行");
        }
        boolean enterprise = gitMode || !releaseDagId().isEmpty();
        Map<String, Object> job = store.prepareRun(user, jobId, enterprise);
        String jobName = str(job.get("name"));
        int maxRetries = job.get("maxRetries") instanceof Number n ? n.intValue() : 0;
        long timeoutMs = (job.get("timeoutSec") instanceof Number n ? n.longValue() : 300L) * 1000L;

        boolean hasBinding = job.get("approvedApprovalId") != null || job.get("approvedPayloadSha256") != null;
        if ((hasBinding && approvalService == null) || (gitMode && !hasBinding)) {
            throw EtlRelease.approvalRequired();
        }
        EtlRelease release = hasBinding ? approvalService.verifiedJobRelease(job) : null;
        boolean dispatch = enterprise && release != null;
        boolean gitRun = dispatch && release.gitManaged();
        String ssoToken = null;
        List<Map<String, Object>> resolvedTasks;
        if (dispatch) {
            // Only an executed, tenant-bound snapshot can run without a personal table check.
            resolvedTasks = release.tasks();
        }
        else {
            resolvedTasks = resolveJobTasks(user, job);
            ssoToken = auth.requireUserSsoToken(user);
            preflightResolvedTasks(user, clientIp, jobId, resolvedTasks, ssoToken);
            if (release != null && !release.tasks().equals(resolvedTasks)) {
                throw EtlRelease.approvalRequired();
            }
            if (release == null && approvalService != null && approvalService.config().requireEtlApproval()) {
                for (Map<String, Object> task : resolvedTasks) {
                    if (!Boolean.TRUE.equals(task.get("readOnly"))) {
                        String schema = str(task.get("schema"));
                        String target = approvalService.classifyDdl(str(task.get("sql")), schema).targetSchema();
                        if (!approvalService.config().isSandboxSchema(nonBlank(target, schema))) {
                            throw EtlRelease.approvalRequired();
                        }
                    }
                }
            }
        }

        List<Map<String, Object>> taskResults = new ArrayList<>();
        long t0Ns = System.nanoTime();
        boolean allOk = true;
        String firstErr = null;
        String runId = store.insertJobRunStart(user, jobId, job, normalizedTrigger, dispatch,
                gitRun ? release.approvalId() : null);
        boolean useAirflow = airflowEnabled || gitRun;
        boolean stillRunning = false;
        if (gitRun) {
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskName", jobName);
            task.put("scheduler", "AIRFLOW3");
            task.put("approvalId", release.approvalId());
            task.put("airflowDagId", release.dagId());
            task.put("airflowRunId", "uqp_" + runId);
            try {
                Airflow3Client.Run remote = approvalService.gitReleases().trigger(release, runId);
                String state = remote.state();
                task.put("airflowState", state);
                task.put("bundleVersion", remote.bundleVersion());
                stillRunning = state.equals("queued") || state.equals("running");
                allOk = stillRunning || state.equals("success");
                if (!allOk) firstErr = "Airflow 3 作业执行失败";
            }
            catch (WorkspaceApiException error) {
                // An ambiguous POST must only be reconciled by its original run ID.
                stillRunning = "AIRFLOW_SUBMISSION_UNKNOWN".equals(error.code());
                allOk = false;
                firstErr = error.getMessage();
                task.put("airflowState", stillRunning ? "unknown" : "failed");
            }
            task.put("status", stillRunning ? "RUNNING" : (allOk ? "SUCCEEDED" : "FAILED"));
            if (firstErr != null) task.put("error", firstErr);
            taskResults.add(task);
        }
        else if (useAirflow) {
            long afStartNs = System.nanoTime();
            String dagId = airflow.defaultDagId();
            String airflowRunId = "uqp_" + runId;
            try {
                Map<String, Object> conf = new LinkedHashMap<>();
                conf.put("runId", runId);
                conf.put("jobId", jobId);
                conf.put("jobName", jobName);
                conf.put("tenant", user.tenant());
                conf.put("account", user.account());
                if (dispatch) {
                    conf.put("approvalId", release.approvalId());
                    conf.put("payloadSha256", release.payloadSha256());
                    conf.put("servicePrincipalId", str(job.get("servicePrincipalId")));
                    conf.put("servicePrincipalClientId", release.clientId());
                }
                conf.put("tasks", resolvedTasks);
                // Only the opt-in k8s-local demo replays interactive queries. Enterprise DAGs
                // execute the checked task snapshot independently of the submitter's session.
                if (!demoCallbackUrl.isBlank() && "uqp_workspace_runner".equals(dagId)) {
                    if (resolvedTasks.stream().anyMatch(task -> "TRINO".equals(task.get("engine")))) {
                        conf.put("bearerToken", ssoToken);
                    }
                    if (sessionCookie != null && !sessionCookie.isBlank()
                            && resolvedTasks.stream().anyMatch(task -> "SPARK".equals(task.get("engine")))) {
                        conf.put("workspaceUrl", demoCallbackUrl);
                        conf.put("sessionCookie", sessionCookie);
                    }
                }

                Map<String, Object> triggered = airflow.triggerDagRun(dagId, airflowRunId, conf);
                Map<String, Object> polled = airflow.waitForDagRun(dagId, airflowRunId, Math.min(timeoutMs, 90_000L),
                        Boolean.TRUE.equals(job.get("canViewLogs")));
                String state = String.valueOf(polled.getOrDefault("state", triggered.getOrDefault("state", "unknown"))).toLowerCase();
                String uiUrl = String.valueOf(polled.getOrDefault("airflowUiUrl", triggered.getOrDefault("airflowUiUrl", "")));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> taskInstances = (List<Map<String, Object>>) polled.getOrDefault("taskInstances", List.of());
                String combinedLog = taskInstances.stream()
                        .map(ti -> "[" + ti.get("taskId") + " | " + ti.get("state") + "]\n" + ti.getOrDefault("log", ""))
                        .reduce((a, b) -> a + "\n\n" + b)
                        .orElse("");

                boolean succeeded = "success".equals(state);
                boolean inProgress = "queued".equals(state) || "running".equals(state)
                        || "up_for_retry".equals(state) || "up_for_reschedule".equals(state);
                String taskStatus;
                if (succeeded) {
                    taskStatus = "SUCCEEDED";
                }
                else if (inProgress) {
                    stillRunning = true;
                    taskStatus = "RUNNING";
                }
                else {
                    allOk = false;
                    taskStatus = "FAILED";
                    firstErr = "Airflow DAG Run [" + airflowRunId + "] 终态为 " + state + "，请查看 Airflow 任务日志";
                }
                long afDur = Math.max(0L, (System.nanoTime() - afStartNs) / 1_000_000L);
                if (metrics != null) {
                    metrics.recordBackend("airflow", succeeded ? "success" : (inProgress ? "running" : "error"), afDur);
                }
                for (Map<String, Object> rt : resolvedTasks) {
                    Map<String, Object> tr = new LinkedHashMap<>();
                    tr.put("taskName", rt.get("name"));
                    tr.put("engine", rt.get("engine"));
                    tr.put("scheduler", "AIRFLOW");
                    tr.put("airflowDagId", dagId);
                    tr.put("airflowRunId", airflowRunId);
                    tr.put("airflowUiUrl", uiUrl);
                    tr.put("airflowState", state);
                    tr.put("status", taskStatus);
                    tr.put("attempts", 1);
                    tr.put("durationMs", afDur);
                    tr.put("rowCount", 0L);
                    tr.put("airflowLog", JobLogRedactor.redact(combinedLog));
                    tr.put("error", (succeeded || inProgress) ? null : firstErr);
                    taskResults.add(tr);
                }
            }
            catch (RuntimeException e) {
                long errDur = Math.max(0L, (System.nanoTime() - afStartNs) / 1_000_000L);
                if (metrics != null) {
                    metrics.recordBackend("airflow", "error", errDur);
                }
                allOk = false;
                firstErr = "Apache Airflow 调度触发失败：" + e.getMessage();
                taskResults.add(Map.of(
                        "taskName", jobName,
                        "scheduler", "AIRFLOW",
                        "airflowDagId", dagId,
                        "airflowRunId", airflowRunId,
                        "status", "FAILED",
                        "durationMs", errDur,
                        "rowCount", 0L,
                        "error", firstErr));
            }
        }
        else if (allOk) {
            for (Map<String, Object> rt : resolvedTasks) {
                String taskName = str(rt.get("name"));
                String sql = str(rt.get("sql"));
                String cid = str(rt.get("cid"));
                String engine = str(rt.get("engine"));
                String catalog = str(rt.get("catalog"));
                String schema = str(rt.get("schema"));
                boolean readOnly = Boolean.TRUE.equals(rt.get("readOnly"));
                String qid = str(rt.get("queryId"));

                if ("SPARK".equalsIgnoreCase(engine) && sparkEtl != null && sparkEtl.isEnabled()) {
                    long spStart = System.currentTimeMillis();
                    try {
                        Map<String, Object> sparkRes = sparkEtl.executeSql(
                                user, sql, schema.isBlank() ? "default" : schema, readOnly, 500, (int) Math.min(timeoutMs / 1000L, 300L),
                                (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "job", jobId,
                                        clientIp, Map.of("executionId", id, "authorization", detail)));
                        long spDur = System.currentTimeMillis() - spStart;
                        if (metrics != null) {
                            metrics.recordBackend("spark", "success", spDur);
                        }
                        Map<String, Object> tr = new LinkedHashMap<>();
                        tr.put("taskName", taskName);
                        tr.put("engine", "SPARK");
                        tr.put("channel", "DIRECT_SPARK_CONNECT");
                        tr.put("scheduler", "DIRECT");
                        tr.put("status", "SUCCEEDED");
                        tr.put("attempts", 1);
                        tr.put("durationMs", spDur);
                        tr.put("rowCount", sparkRes.getOrDefault("rowCount", 0));
                        tr.put("authorizedTables", sparkRes.getOrDefault("authorizedTables", List.of()));
                        tr.put("error", null);
                        taskResults.add(tr);
                    }
                    catch (RuntimeException e) {
                        long spDur = System.currentTimeMillis() - spStart;
                        if (metrics != null) {
                            metrics.recordBackend("spark", "error", spDur);
                        }
                        allOk = false;
                        firstErr = e.getMessage();
                        Map<String, Object> tr = new LinkedHashMap<>();
                        tr.put("taskName", taskName);
                        tr.put("engine", "SPARK");
                        tr.put("channel", "DIRECT_SPARK_CONNECT");
                        tr.put("scheduler", "DIRECT");
                        tr.put("status", "FAILED");
                        tr.put("attempts", 1);
                        tr.put("durationMs", spDur);
                        tr.put("rowCount", 0L);
                        tr.put("error", firstErr);
                        taskResults.add(tr);
                        break;
                    }
                    continue;
                }

                ExecutionSession exec = null;
                int attempts = 0;
                for (int r = 0; r <= maxRetries; r++) {
                    attempts = r + 1;
                    exec = bridge.executeSync(
                            user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                            qid.isEmpty() ? null : qid, "作业:" + jobName + "/" + taskName,
                            cid, engine, catalog, schema, sql, readOnly, 200, Math.min(timeoutMs, 60_000L));
                    if ("SUCCEEDED".equals(exec.status)) {
                        break;
                    }
                }
                Map<String, Object> view = exec.toView();
                long tdur = view.get("durationMs") instanceof Number n ? n.longValue() : 0L;
                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("taskName", taskName);
                tr.put("engine", "TRINO");
                tr.put("scheduler", "DIRECT");
                tr.put("status", exec.status);
                tr.put("attempts", attempts);
                tr.put("durationMs", tdur);
                tr.put("rowCount", exec.totalRows);
                tr.put("gatewayQueryId", exec.gatewayQueryId);
                tr.put("error", exec.error != null ? exec.error.message() : null);
                taskResults.add(tr);

                if (!"SUCCEEDED".equals(exec.status)) {
                    allOk = false;
                    firstErr = exec.error != null ? exec.error.message() : ("任务 " + taskName + " 执行失败");
                    break;
                }
            }
        }

        long totalDur = Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L);
        String finalStatus = stillRunning ? "RUNNING" : (allOk ? "SUCCEEDED" : "FAILED");
        if (stillRunning) {
            store.updateJobRunProgress(user.tenant(), jobId, runId, totalDur, taskResults);
        }
        else {
            store.finishJobRun(user.tenant(), jobId, runId, finalStatus, totalDur, taskResults, firstErr);
        }
        workspaceStore.audit(user.tenant(), user.account(), "JOB_RUN", "job", jobId, clientIp,
                Map.of("runId", runId, "status", finalStatus, "scheduler", useAirflow ? "AIRFLOW" : "DIRECT", "durationMs", totalDur));
        return store.getJobRun(user, runId);
    }

    public Map<String, Object> getRunAirflowLogs(AuthenticatedUser user, String runId)
    {
        JsonNode results = store.logTasks(user, runId);
        String dagId = airflow != null ? airflow.defaultDagId() : "uqp_workspace_runner";
        String airflowRunId = "";
        String cachedLog = "";
        for (JsonNode task : results) {
            String recorded = task.path("airflowRunId").asText("");
            String recordedDag = task.path("airflowDagId").asText("");
            String log = task.path("airflowLog").asText("");
            if (recorded.isBlank() && recordedDag.isBlank() && log.isBlank()) continue;
            if ("AIRFLOW3".equals(task.path("scheduler").asText()) && ("uqp_" + runId).equals(recorded)) {
                // The legacy log reader is scoped to a different DAG. Expose only the ACL-checked local status.
                return Map.of("runId", runId, "enabled", false, "dagId", recordedDag, "dagRunId", recorded,
                        "cachedLog", "Airflow 3 运行状态 " + task.path("airflowState").asText("unknown")
                                + "，详细日志请在企业 Airflow 查看", "taskInstances", List.of());
            }
            // Never infer a new target for old or conflicting records, or accept a DAG/run supplied by the UI.
            if (!dagId.equals(recordedDag) || !("uqp_" + runId).equals(recorded)) {
                throw WorkspaceApiException.notFound("该运行没有可验证的 Airflow 日志绑定");
            }
            airflowRunId = recorded;
            if (cachedLog.isEmpty()) cachedLog = JobLogRedactor.redact(log);
        }
        boolean enabled = airflow != null && airflow.isEnabled();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("enabled", enabled);
        out.put("dagId", dagId);
        out.put("dagRunId", airflowRunId);
        out.put("cachedLog", cachedLog);
        if (!enabled || airflowRunId.isBlank()) {
            out.put("taskInstances", List.of());
            return out;
        }
        Map<String, Object> dagRun = airflow.getDagRun(dagId, airflowRunId);
        List<Map<String, Object>> tasks = airflow.listTaskInstances(dagId, airflowRunId);
        for (Map<String, Object> ti : tasks) {
            String tid = String.valueOf(ti.get("taskId"));
            int tries = ti.get("tryNumber") instanceof Number n ? n.intValue() : 1;
            ti.put("log", airflow.getTaskLog(dagId, airflowRunId, tid, tries));
        }
        // A slow upstream call may outlive a user's grant. Check again before returning content.
        store.logTasks(user, runId);
        out.put("state", dagRun.get("state"));
        out.put("airflowUiUrl", dagRun.getOrDefault("airflowUiUrl", ""));
        out.put("taskInstances", tasks);
        return out;
    }

    public Map<String, Object> previewPrepFlow(AuthenticatedUser user, String clientIp, JsonNode body)
    {
        String cid = body.path("sourceCid").asText("").trim();
        String engine = nonBlank(body.path("sourceEngine").asText(""), "TRINO");
        String catalog = body.path("sourceCatalog").asText("").trim();
        String schema = body.path("sourceSchema").asText("").trim();
        String table = body.path("sourceTable").asText("").trim();
        if (cid.isEmpty() || table.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_SOURCE", "请选择真实数据源与目标数据表");
        }
        String compiledSql = PrepSqlCompiler.compile(engine, catalog, schema, table, body.get("steps"));
        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "可视化数据准备预览:" + table, cid, engine, catalog, schema, compiledSql, true, 200, 30_000L);
        return Map.of("compiledSql", compiledSql, "execution", exec.toView());
    }

    public Map<String, Object> probeIngestionPipeline(AuthenticatedUser user, String clientIp, String pipelineId)
    {
        Map<String, Object> p = store.requirePipeline(user, pipelineId, "VIEWER");
        String cid = str(p.get("targetCid")).trim();
        String engine = nonBlank(str(p.get("targetEngine")), "TRINO");
        String catalog = str(p.get("targetCatalog")).trim();
        String schema = str(p.get("targetSchema")).trim();
        String table = str(p.get("targetTable")).trim();
        if (cid.isEmpty()) {
            return store.updateIngestionProbeResult(user, pipelineId, "ERROR", 0, "未绑定目标数据源（targetCid）");
        }
        String sql = !table.isEmpty()
                ? "SELECT COUNT(*) AS row_count FROM " + SqlSafetyGuard.buildQualifiedTable(engine, catalog, schema, table)
                : ("TRINO".equalsIgnoreCase(engine) && !catalog.isEmpty() && !schema.isEmpty()
                        ? "SHOW TABLES FROM " + SqlSafetyGuard.requireSafeIdent(catalog, "Catalog") + "." + SqlSafetyGuard.requireSafeIdent(schema, "Schema")
                        : "SHOW TABLES");
        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "管道连通性探测:" + str(p.get("name")), cid, engine, catalog, schema, sql, true, 100, 25_000L);
        if ("SUCCEEDED".equals(exec.status)) {
            long rows = exec.totalRows;
            if (!table.isEmpty() && !exec.previewRows.isEmpty() && !exec.previewRows.getFirst().isEmpty()) {
                Object v = exec.previewRows.getFirst().getFirst();
                if (v instanceof Number n) rows = n.longValue();
                else {
                    try { rows = Long.parseLong(String.valueOf(v)); } catch (Exception ignored) {}
                }
            }
            String msg = !table.isEmpty()
                    ? "探测成功，目标表当前记录数：" + rows + " 行"
                    : "探测成功，当前 Schema 共发现 " + rows + " 张表";
            return store.updateIngestionProbeResult(user, pipelineId, "HEALTHY", rows, msg);
        }
        String errMsg = exec.error != null ? exec.error.message() : "网关执行探测失败";
        return store.updateIngestionProbeResult(user, pipelineId, "ERROR", 0, errMsg);
    }

    /** Local callbacks and direct execution cannot be promoted to an enterprise release. */
    public String releaseDagId()
    {
        return airflow != null && airflow.isEnabled() && demoCallbackUrl.isBlank() ? airflow.defaultDagId() : "";
    }

    public List<Map<String, Object>> preflightJobTasks(AuthenticatedUser user, String clientIp, Map<String, Object> job)
    {
        List<Map<String, Object>> resolved = resolveJobTasks(user, job);
        preflightResolvedTasks(user, clientIp, str(job.get("id")), resolved, auth.requireUserSsoToken(user));
        return resolved;
    }

    private List<Map<String, Object>> resolveJobTasks(AuthenticatedUser user, Map<String, Object> job)
    {
        JsonNode tasksNode = WorkspaceJson.MAPPER.valueToTree(job.get("tasks"));
        if (tasksNode == null || !tasksNode.isArray() || tasksNode.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_JOB_TASKS", "该作业尚未配置任何 SQL 任务节点");
        }
        List<Map<String, Object>> resolved = new ArrayList<>();
        int idx = 0;
        for (JsonNode t : tasksNode) {
            idx++;
            String sql = t.path("sql").asText("").trim();
            String cid = t.path("cid").asText("").trim();
            String engine = nonBlank(t.path("engine").asText(""), "TRINO").toUpperCase();
            String catalog = t.path("catalog").asText("").trim();
            String schema = t.path("schema").asText("").trim();
            boolean readOnly = t.path("readOnly").asBoolean(true);
            String qid = t.path("queryId").asText("").trim();
            if (!qid.isEmpty()) {
                Map<String, Object> q = workspaceStore.getQuery(user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), qid);
                if (sql.isEmpty()) {
                    sql = str(q.get("sql")).trim();
                    if (cid.isEmpty()) cid = str(q.get("cid")).trim();
                    if (catalog.isEmpty()) catalog = str(q.get("catalog")).trim();
                    if (schema.isEmpty()) schema = str(q.get("schema")).trim();
                    engine = nonBlank(str(q.get("engine")), engine).toUpperCase();
                }
            }
            if (sql.isEmpty()) {
                throw WorkspaceApiException.badRequest("EMPTY_TASK_SQL", "第 " + idx + " 个任务节点缺少可执行 SQL");
            }
            Map<String, Object> rt = new LinkedHashMap<>();
            rt.put("name", nonBlank(t.path("name").asText(""), "任务-" + idx));
            rt.put("queryId", qid);
            rt.put("sql", sql);
            rt.put("cid", cid);
            rt.put("engine", engine);
            rt.put("catalog", catalog);
            rt.put("schema", schema);
            rt.put("readOnly", readOnly);
            resolved.add(rt);
        }
        return resolved;
    }

    private void preflightResolvedTasks(
            AuthenticatedUser user,
            String clientIp,
            String jobId,
            List<Map<String, Object>> resolvedTasks,
            String ssoToken)
    {
        boolean airflowEnabled = (airflow != null && airflow.isEnabled())
                || (approvalService != null && approvalService.gitReleases() != null);
        var caller = new TrinoStatementBridge.ResultReader(user.tenant(), user.account(), ssoToken, clientIp,
                user.identity().dedicatedEndpoint());
        for (int index = 0; index < resolvedTasks.size(); index++) {
            var task = resolvedTasks.get(index);
            String engine = str(task.get("engine"));
            String sql = str(task.get("sql"));
            String schema = str(task.get("schema"));
            boolean readOnly = Boolean.TRUE.equals(task.get("readOnly"));
            try {
                switch (engine) {
                    case "TRINO" -> bridge.checkTaskAccess(caller, str(task.get("cid")), str(task.get("catalog")), schema, sql, readOnly);
                    case "SPARK" -> {
                        if (sparkEtl == null || (!airflowEnabled && !sparkEtl.isEnabled())) {
                            throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置 Spark 任务通道");
                        }
                        if (user.identity().sparkQuota() <= 0) {
                            throw new WorkspaceApiException(403, "SPARK_QUOTA_ZERO",
                                    "租户 " + user.tenant() + " 的 Spark ETL 并发配额为 0，请联系管理员开通");
                        }
                        sparkEtl.checkTaskAccess(user.account(), sql, schema, readOnly, jobId,
                                (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "job", id, clientIp, detail));
                    }
                    default -> throw WorkspaceApiException.badRequest("UNSUPPORTED_ENGINE", "无法检查该引擎的表权限");
                }
            }
            catch (WorkspaceApiException e) {
                workspaceStore.audit(user.tenant(), user.account(), "JOB_AUTHZ_DENIED", "job", jobId, clientIp,
                        Map.of("taskNumber", index + 1, "engine", engine, "code", e.code()));
                throw e;
            }
        }
    }

    public Map<String, Object> triggerApprovedPipeline(AuthenticatedUser user, String clientIp, String pipelineId)
    {
        Map<String, Object> p = store.requirePipeline(user, pipelineId, "EDITOR");
        String spId = str(p.get("servicePrincipalId"));
        String approvedSha = str(p.get("approvedPayloadSha256"));
        String expectedSha = ApprovalService.computePipelineSha256(p, spId);
        if (approvedSha.isEmpty() || !approvedSha.equals(expectedSha)) {
            throw new WorkspaceApiException(
                    403,
                    "INGESTION_APPROVAL_REQUIRED",
                    "数据入湖管道尚未通过上线审批，请先绑定 OAuth2.0 服务主体并提交审批",
                    Map.of("pipelineId", pipelineId));
        }
        String spClientId = "";
        if (principalStore != null) {
            spClientId = str(principalStore.requireActiveServicePrincipal(user.tenant(), spId).get("oauthClientId"));
        }
        if (airflow != null && airflow.isEnabled()) {
            String dagId = airflow.defaultDagId();
            String runId = "uqp_ing_" + System.currentTimeMillis();
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("pipelineId", pipelineId);
            conf.put("pipelineName", str(p.get("name")));
            conf.put("connectorType", str(p.get("connectorType")));
            conf.put("tenant", user.tenant());
            conf.put("servicePrincipalId", spId);
            conf.put("servicePrincipalClientId", spClientId);
            conf.put("targetTable", str(p.get("targetTable")));
            conf.put("tasks", List.of());
            Map<String, Object> triggered = airflow.triggerDagRun(dagId, runId, conf);
            workspaceStore.audit(user.tenant(), user.account(), "INGESTION_TRIGGER", "ingestion", pipelineId, clientIp,
                    Map.of("airflowDagId", dagId, "airflowRunId", runId, "servicePrincipalId", spId),
                    principalStore == null ? null : principalStore.findPrincipalIdForAccount(user.tenant(), user.account()),
                    user.account(),
                    str(p.get("approvedApprovalId")));
            return store.updateIngestionProbeResult(user, pipelineId, "RUNNING", 0,
                    "已按服务主体 " + spClientId + " 下发企业 Airflow 运行：" + triggered.getOrDefault("dagRunId", runId));
        }
        workspaceStore.audit(user.tenant(), user.account(), "INGESTION_TRIGGER", "ingestion", pipelineId, clientIp,
                Map.of("mode", "PROBE_SYNC", "servicePrincipalId", spId),
                principalStore == null ? null : principalStore.findPrincipalIdForAccount(user.tenant(), user.account()),
                user.account(),
                str(p.get("approvedApprovalId")));
        return probeIngestionPipeline(user, clientIp, pipelineId);
    }
}
