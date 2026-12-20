package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.JobRunPolicy;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.PrepSqlCompiler;
import io.uqp.workspace.support.SqlSafetyGuard;
import io.uqp.workspace.support.WorkspaceMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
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
    private final ApprovalService approvalService;
    private final PrincipalStore principalStore;
    private final JobRunPolicy jobRunPolicy;
    private final JobNotificationDispatcher notifier;
    private final boolean localTrinoOnly;

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge)
    {
        this(store, workspaceStore, auth, bridge, null, null, null);
    }

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            AirflowClient airflow,
            SparkEtlClient sparkEtl,
            WorkspaceMetrics metrics)
    {
        this(store, workspaceStore, auth, bridge, airflow, sparkEtl, metrics,
                new JobTaskPreflight(workspaceStore, auth, bridge, airflow, sparkEtl, store), null, null);
    }

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            AirflowClient airflow,
            SparkEtlClient sparkEtl,
            WorkspaceMetrics metrics,
            JobTaskPreflight preflight,
            ApprovalService approvalService,
            PrincipalStore principalStore)
    {
        this(store, workspaceStore, auth, bridge, airflow, sparkEtl, metrics, preflight, approvalService, principalStore, null);
    }

    public EngineeringService(
            EngineeringStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            AirflowClient airflow,
            SparkEtlClient sparkEtl,
            WorkspaceMetrics metrics,
            JobTaskPreflight preflight,
            ApprovalService approvalService,
            PrincipalStore principalStore,
            JobNotificationDispatcher notifier)
    {
        this.store = store;
        this.workspaceStore = workspaceStore;
        this.auth = auth;
        this.bridge = bridge;
        this.airflow = airflow;
        this.sparkEtl = sparkEtl;
        this.metrics = metrics;
        this.jobRunPolicy = new JobRunPolicy(preflight, approvalService);
        this.localTrinoOnly = preflight.localTrinoOnly();
        this.approvalService = approvalService;
        this.principalStore = principalStore;
        this.notifier = notifier;
    }

    public Map<String, Object> testJobNotification(AuthenticatedUser user, String clientIp, String jobId)
    {
        store.getJob(user, jobId, io.uqp.workspace.support.JobAccess.Action.EDIT);
        if (notifier == null) {
            throw new WorkspaceApiException(503, "NOTIFIER_UNAVAILABLE", "当前环境未启用作业告警通知服务");
        }
        return notifier.sendTest(user.tenant(), jobId, user.account(), clientIp);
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

    public Map<String, Object> backfill(AuthenticatedUser user, String clientIp, String jobId, JsonNode request, boolean preview)
    {
        Map<String, Object> job = store.prepareRun(user, jobId, true);
        // A backfill is always a dispatch of the published version. No path into personal preflight.
        if (!jobRunPolicy.gitEnabled() || job.get("approvedApprovalId") == null) throw EtlRelease.approvalRequired();
        if (!approvalService.gitReleases().connected()) {
            throw new WorkspaceApiException(503, "GIT_REVIEW_NOT_CONFIGURED", "尚未接入企业 Git，无法提交区间补数");
        }
        EtlRelease release = jobRunPolicy.authorize(user, clientIp, job).dispatch();
        if (release == null || !release.gitManaged()) throw EtlRelease.approvalRequired();
        var result = store.backfills().submit(user, job, release, request, preview);
        if (!preview && result.get("batchId") != null) {
            workspaceStore.audit(user.tenant(), user.account(), "JOB_BACKFILL", "job", jobId, clientIp,
                    Map.of("batchId", result.get("batchId"), "approvalId", release.approvalId(),
                            "from", result.get("from"), "to", result.get("to"), "failedOnly", result.get("failedOnly")));
        }
        return result;
    }

    public Map<String, Object> runJob(AuthenticatedUser user, String clientIp, String jobId, String triggerType)
    {
        return runJob(user, clientIp, jobId, triggerType, null);
    }

    /** Hosted execution resolves the approved tasks independently. No operator or task data crosses this boundary. */
    static Map<String, Object> releaseTrigger(Map<String, Object> job, String runId, LocalDate businessDate, EtlRelease release)
    {
        return releaseTrigger(job, runId, businessDate, release, Map.of());
    }

    static Map<String, Object> releaseTrigger(Map<String, Object> job, String runId, LocalDate businessDate,
            EtlRelease release, Map<String, String> parameters)
    {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("runId", runId);
        conf.put("jobId", job.get("id"));
        conf.put("tenant", job.get("tenantId"));
        if (businessDate != null) conf.put("businessDate", businessDate.toString());
        if (parameters != null && !parameters.isEmpty()) conf.put("parameters", parameters);
        if (release != null) {
            conf.put("approvalId", release.approvalId());
            conf.put("payloadSha256", release.payloadSha256());
            conf.put("servicePrincipalId", str(job.get("servicePrincipalId")));
            conf.put("servicePrincipalClientId", release.clientId());
        }
        return conf;
    }

    public Map<String, Object> runJob(AuthenticatedUser user, String clientIp, String jobId, String triggerType,
            LocalDate requestedDate)
    {
        return runJob(user, clientIp, jobId, triggerType, requestedDate, null);
    }

    public Map<String, Object> runJob(AuthenticatedUser user, String clientIp, String jobId, String triggerType,
            LocalDate requestedDate, JsonNode requestedParams)
    {
        String normalizedTrigger = nonBlank(triggerType, "MANUAL");
        if ("REPAIR".equalsIgnoreCase(normalizedTrigger.strip())
                || ((jobRunPolicy.gitEnabled() || jobRunPolicy.hosted()) && "SCHEDULED".equalsIgnoreCase(normalizedTrigger.strip()))) {
            throw WorkspaceApiException.badRequest("INVALID_TRIGGER", "不能手工指定修复或已发布的周期运行");
        }
        if ("BACKFILL".equalsIgnoreCase(normalizedTrigger.strip())) {
            throw WorkspaceApiException.badRequest("INVALID_TRIGGER", "补数须通过区间补数入口确认并排队");
        }
        boolean airflowEnabled = airflow != null && airflow.isEnabled();
        if ((jobRunPolicy.gitEnabled() || airflowEnabled) && "SYNC_LOCAL".equalsIgnoreCase(normalizedTrigger)) {
            throw WorkspaceApiException.badRequest("INVALID_TRIGGER", "已启用 Airflow，作业不能指定本地直连执行");
        }
        Map<String, Object> job = store.prepareRun(user, jobId, jobRunPolicy.enterprise());
        String jobName = str(job.get("name"));
        int maxRetries = job.get("maxRetries") instanceof Number n ? n.intValue() : 0;
        long timeoutMs = (job.get("timeoutSec") instanceof Number n ? n.longValue() : 300L) * 1000L;

        if (requestedDate != null && job.get("approvedApprovalId") == null && !job.containsKey("businessDateOffsetDays")) {
            throw WorkspaceApiException.badRequest("INVALID_BUSINESS_DATE", "该作业没有启用业务日期");
        }
        JobRunPolicy.Plan plan = jobRunPolicy.authorize(user, clientIp, job);
        EtlRelease release = plan.dispatch();
        boolean dispatch = release != null;
        boolean gitRun = dispatch && release.gitManaged();
        boolean hosted = jobRunPolicy.hosted();
        if (hosted && (!dispatch || !airflowEnabled || !release.dagId().equals(airflow.defaultDagId()))) {
            throw EtlRelease.approvalRequired();
        }
        Map<String, String> declaredParams = dispatch ? release.parameters() : JobParameters.fromMap(job.get("parameters"));
        Map<String, String> runParameters = JobParameters.mergeOverrides(declaredParams, requestedParams);
        // Only pass overrides in Airflow conf when caller supplied parameters or declared defaults exist
        Map<String, String> airflowRunParams = (requestedParams != null && requestedParams.isObject() && !requestedParams.isEmpty())
                ? runParameters : (declaredParams.isEmpty() ? Map.of() : runParameters);
        JsonNode templates = WorkspaceJson.MAPPER.valueToTree(plan.tasks());
        JobGraph graph = JobGraph.parse(templates);
        LocalDate businessDate = resolveDate(dispatch ? release.timezone() : str(job.get("timezone")), templates, requestedDate);
        // Only a derived execution copy may change. The Git/Hosted DAG binds its own approved templates.
        List<Map<String, Object>> resolvedTasks = (gitRun || hosted) ? plan.tasks()
                : plan.tasks().stream().map(task -> bindDirectTask(task, businessDate, runParameters)).toList();

        List<Map<String, Object>> taskResults = new ArrayList<>();
        long t0Ns = System.nanoTime();
        boolean allOk = true;
        String firstErr = null;
        String runId = store.insertJobRunStart(user, jobId, job, normalizedTrigger, dispatch,
                gitRun ? release.approvalId() : null, businessDate, hosted ? release : null,
                hosted ? airflowRunParams : Map.of());
        boolean useAirflow = airflowEnabled || gitRun;
        String schedulerName = gitRun ? "AIRFLOW3" : (useAirflow ? "AIRFLOW" : "DIRECT");
        if (notifier != null) {
            notifier.onRunStarted(user.tenant(), jobId, runId, normalizedTrigger, schedulerName);
        }
        boolean stillRunning = false;
        if (gitRun) {
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskName", jobName);
            task.put("scheduler", "AIRFLOW3");
            task.put("approvalId", release.approvalId());
            task.put("payloadSha256", release.payloadSha256());
            task.put("airflowDagId", release.dagId());
            task.put("airflowRunId", "uqp_" + runId);
            try {
                // Keep the durable pin even when the POST response is lost and progress replaces the task JSON.
                Airflow3Client.Run remote = approvalService.gitReleases().trigger(release, runId, businessDate, airflowRunParams,
                        version -> task.put("bundleVersion", version));
                String state = remote.state();
                task.put("airflowState", state);
                stillRunning = state.equals("queued") || state.equals("running");
                allOk = stillRunning || state.equals("success");
                if (!allOk) firstErr = "Airflow 3 作业执行失败";
            }
            catch (WorkspaceApiException error) {
                // An ambiguous POST must only be reconciled by its original run ID.
                String state = Airflow3Client.submissionFailureState(error);
                stillRunning = "unknown".equals(state);
                allOk = false;
                firstErr = error.getMessage();
                task.put("airflowState", state);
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
                Map<String, Object> conf = releaseTrigger(job, runId, businessDate, release, airflowRunParams);
                if (!hosted) {
                    conf.put("jobName", jobName);
                    conf.put("account", user.account());
                    // The original shared runner executes its tasks serially in graph order.
                    conf.put("tasks", graph.explicit() ? graph.order().stream().map(resolvedTasks::get).toList() : resolvedTasks);
                }

                long waitMs = Math.min(timeoutMs, 90_000L);
                Map<String, Object> polled;
                if (hosted) {
                    polled = airflow.submitHosted(dagId, airflowRunId, conf, waitMs);
                }
                else {
                    airflow.triggerDagRun(dagId, airflowRunId, conf);
                    polled = airflow.waitForDagRun(dagId, airflowRunId, waitMs, Boolean.TRUE.equals(job.get("canViewLogs")));
                }
                String state = String.valueOf(polled.getOrDefault("state", "unknown")).toLowerCase();
                String uiUrl = String.valueOf(polled.getOrDefault("airflowUiUrl", ""));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> taskInstances = (List<Map<String, Object>>) polled.getOrDefault("taskInstances", List.of());
                String combinedLog = taskInstances.stream()
                        .map(ti -> "[" + ti.get("taskId") + " | " + ti.get("state") + "]\n" + ti.getOrDefault("log", ""))
                        .reduce((a, b) -> a + "\n\n" + b)
                        .orElse("");

                boolean succeeded = "success".equals(state);
                boolean inProgress = "queued".equals(state) || "running".equals(state)
                        || "up_for_retry".equals(state) || "up_for_reschedule".equals(state) || (hosted && "unknown".equals(state));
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
                // The legacy runner returns no per-node outcome for an explicit graph.
                List<Map<String, Object>> reports = hosted || graph.explicit() ? List.of(Map.of("name", jobName)) : resolvedTasks;
                for (Map<String, Object> rt : reports) {
                    Map<String, Object> tr = new LinkedHashMap<>();
                    tr.put("taskName", rt.get("name"));
                    if (rt.containsKey("engine")) tr.put("engine", rt.get("engine"));
                    tr.put("scheduler", "AIRFLOW");
                    tr.put("airflowDagId", dagId);
                    tr.put("airflowRunId", airflowRunId);
                    tr.put("airflowUiUrl", uiUrl);
                    tr.put("airflowState", state);
                    tr.put("status", taskStatus);
                    tr.put("attempts", 1);
                    tr.put("durationMs", afDur);
                    tr.put("rowCount", 0L);
                    if (!hosted) tr.put("airflowLog", JobLogRedactor.redact(combinedLog));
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
        else {
            var failed = new java.util.HashSet<String>();
            for (int index : graph.order()) {
                Map<String, Object> task = resolvedTasks.get(index);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("taskName", task.get("name"));
                result.put("engine", task.get("engine"));
                result.put("scheduler", "DIRECT");
                if (graph.explicit()) result.put("taskKey", graph.key(index));
                taskResults.add(result);
                if (graph.parents(index).stream().anyMatch(failed::contains)) {
                    result.put("status", "SKIPPED");
                    result.put("attempts", 0);
                    result.put("durationMs", 0L);
                    result.put("rowCount", 0L);
                    failed.add(graph.key(index));
                    continue;
                }
                result.put("offsetMs", (System.nanoTime() - t0Ns) / 1_000_000L);
                executeDirectTask(user, clientIp, jobId, jobName, plan.ssoToken(), maxRetries, timeoutMs, task, result);
                if (!"SUCCEEDED".equals(result.get("status"))) {
                    allOk = false;
                    if (firstErr == null) firstErr = nonBlank(str(result.get("error")), "任务执行失败");
                    if (!graph.explicit()) break;
                    failed.add(graph.key(index));
                }
            }
        }

        if (businessDate != null || hosted || !airflowRunParams.isEmpty()) {
            taskResults.replaceAll(result -> {
                Map<String, Object> dated = new LinkedHashMap<>(result);
                if (businessDate != null) dated.put("businessDate", businessDate.toString());
                if (hosted) {
                    HostedLogBinding.bindManual(dated, runId, release);
                    if (!airflowRunParams.isEmpty()) dated.put("parameters", airflowRunParams);
                }
                return dated;
            });
        }
        long totalDur = Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L);
        String finalStatus = stillRunning ? "RUNNING" : (allOk ? "SUCCEEDED" : "FAILED");
        if (stillRunning) {
            store.updateJobRunProgress(user.tenant(), jobId, runId, totalDur, taskResults);
        }
        else {
            store.finishJobRun(user.tenant(), jobId, runId, finalStatus, totalDur, taskResults, firstErr);
            if (notifier != null) {
                notifier.onRunTerminal(user.tenant(), jobId, runId, finalStatus, normalizedTrigger, schedulerName, totalDur);
            }
        }
        workspaceStore.audit(user.tenant(), user.account(), "JOB_RUN", "job", jobId, clientIp,
                Map.of("runId", runId, "status", finalStatus, "scheduler", useAirflow ? "AIRFLOW" : "DIRECT", "durationMs", totalDur));
        return store.getJobRun(user, runId);
    }

    private static LocalDate resolveDate(String timezone, JsonNode tasks, LocalDate requested)
    {
        Integer offset = JobBusinessDate.offset(tasks);
        if (offset == null) {
            if (requested != null) throw WorkspaceApiException.badRequest("INVALID_BUSINESS_DATE", "该作业没有启用业务日期");
            return null;
        }
        try {
            ZoneId zone = ZoneId.of(timezone);
            return requested == null ? LocalDate.now(zone).plusDays(offset) : requested;
        }
        catch (DateTimeException invalid) {
            throw WorkspaceApiException.badRequest("INVALID_BUSINESS_DATE", "作业时区无效，无法确定业务日期");
        }
    }

    private static Map<String, Object> bindDirectTask(Map<String, Object> template, LocalDate businessDate, Map<String, String> parameters)
    {
        String sql = str(template.get("sql"));
        if (businessDate != null) {
            sql = JobBusinessDate.bind(sql, businessDate);
        }
        else if (parameters != null && !parameters.isEmpty()) {
            sql = JobParameters.bind(sql, parameters);
        }
        if (sql.equals(template.get("sql"))) {
            return template;
        }
        Map<String, Object> task = new LinkedHashMap<>(template);
        task.put("sql", sql);
        return task;
    }

    private void executeDirectTask(AuthenticatedUser user, String clientIp, String jobId, String jobName,
            String ssoToken, int maxRetries, long timeoutMs, Map<String, Object> task, Map<String, Object> result)
    {
        String taskName = str(task.get("name"));
        String sql = str(task.get("sql"));
        String engine = str(task.get("engine"));
        String schema = str(task.get("schema"));
        boolean readOnly = Boolean.TRUE.equals(task.get("readOnly"));
        boolean spark = "SPARK".equalsIgnoreCase(engine);
        long start = System.nanoTime();
        result.put("status", "FAILED");
        result.put("attempts", 0);
        result.put("rowCount", 0L);
        try {
            if (spark) {
                if (sparkEtl == null || !sparkEtl.isEnabled()) {
                    result.put("error", "Spark ETL 未启用");
                    return;
                }
                result.put("channel", "DIRECT_SPARK_CONNECT");
                result.put("attempts", 1);
                Map<String, Object> response = sparkEtl.executeSql(
                        user, sql, schema.isBlank() ? "default" : schema, readOnly, 500, (int) Math.min(timeoutMs / 1000L, 300L),
                        (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "job", jobId,
                                clientIp, Map.of("executionId", id, "authorization", detail)));
                result.put("status", "SUCCEEDED");
                result.put("rowCount", response.getOrDefault("rowCount", 0));
                result.put("authorizedTables", response.getOrDefault("authorizedTables", List.of()));
                return;
            }
            String qid = str(task.get("queryId"));
            for (int r = 0; r <= maxRetries; r++) {
                result.put("attempts", r + 1);
                ExecutionSession exec = bridge.executeSync(
                        user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                        qid.isEmpty() ? null : qid, "作业:" + jobName + "/" + taskName,
                        str(task.get("cid")), engine, str(task.get("catalog")), schema, sql, readOnly, 200, Math.min(timeoutMs, 60_000L), true);
                result.put("status", exec.status);
                result.put("rowCount", exec.totalRows);
                result.put("gatewayQueryId", exec.gatewayQueryId);
                result.put("error", exec.error != null ? exec.error.message() : null);
                if ("SUCCEEDED".equals(exec.status)) break;
            }
        }
        catch (RuntimeException e) {
            // A transport failure may follow a committed write. Do not replay it.
            result.put("status", "FAILED");
            result.put("error", JobLogRedactor.redact(nonBlank(e.getMessage(), "任务执行失败")));
        }
        finally {
            long duration = Math.max(0L, (System.nanoTime() - start) / 1_000_000L);
            result.put("durationMs", duration);
            if (spark && metrics != null) {
                metrics.recordBackend("spark", "SUCCEEDED".equals(result.get("status")) ? "success" : "error", duration);
            }
        }
    }

    List<Map<String, Object>> failedTasks(EngineeringStore.TimelineBinding binding)
    {
        var releases = approvalService == null ? null : approvalService.gitReleases();
        if (releases == null) {
            throw new WorkspaceApiException(503, "TIMELINE_UNAVAILABLE", "未配置 Airflow 3 节点查询");
        }
        return releases.failedRunTimeline(binding.dagId(), binding.dagRunId(), binding.bundle(), binding.bundleVersion(),
                binding.origin(), binding.taskKeys());
    }

    Map<String, Object> getRunTimeline(AuthenticatedUser user, String runId)
    {
        var binding = store.timelineBinding(user, runId);
        if (binding == null) return Map.of("tasks", List.of());
        var releases = approvalService == null ? null : approvalService.gitReleases();
        if (releases == null) {
            throw new WorkspaceApiException(503, "TIMELINE_UNAVAILABLE", "未配置 Airflow 3 节点查询");
        }
        var tasks = releases.taskTimeline(binding.dagId(), binding.dagRunId(), binding.origin(), binding.taskKeys());
        // Never hold the DB connection while waiting on Airflow. A viewer can lose access during the call.
        if (!binding.equals(store.timelineBinding(user, runId))) {
            throw new WorkspaceApiException(404, "RUN_NOT_FOUND", "运行记录不存在");
        }
        return Map.of("tasks", tasks);
    }

    public Map<String, Object> getRunAirflowLogs(AuthenticatedUser user, String runId)
    {
        String dagId = airflow != null ? airflow.defaultDagId() : "uqp_workspace_runner";
        String hostedDag = jobRunPolicy.hosted() ? dagId : null;
        var receipt = store.logTasks(user, runId, hostedDag);
        if (receipt.binding() != null) {
            Map<String, Object> logs;
            try {
                logs = airflow.hostedLogs(receipt.binding());
            }
            catch (WorkspaceApiException error) {
                // A revoked grant must still close the detail view, even if the remote receipt also changed.
                if (HostedLogBinding.UNAVAILABLE.equals(error.code())) store.logTasks(user, runId, hostedDag);
                throw error;
            }
            if (!receipt.binding().equals(store.logTasks(user, runId, hostedDag).binding())) {
                throw HostedLogBinding.invalid();
            }
            return logs;
        }
        JsonNode results = receipt.tasks();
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
        store.logTasks(user, runId, hostedDag);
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
        // The preview endpoint never executes caller SQL or opts into unbounded job compilation.
        PrepSqlCompiler.purpose(body);
        var plan = PrepSqlCompiler.plan(body, PrepSqlCompiler.Purpose.PREVIEW);
        boolean spark = "SPARK".equalsIgnoreCase(engine);
        String token = spark ? null : auth.requireUserSsoToken(user);
        var results = new ArrayList<Map<String, String>>();
        // Execute the independent aggregate before sampling. A later LIMIT or empty join
        // must not turn a failed full-input check into a green preview.
        for (var check : plan.qualityChecks()) {
            String key = str(check.get("ruleKey"));
            Map<String, Object> view;
            try {
                view = runPrep(user, clientIp, token, cid, engine, catalog, schema, "质量检查:" + key, str(check.get("sql")), 2);
            }
            catch (WorkspaceApiException e) {
                if ("SPARK_EXECUTION_ERROR".equals(e.code())) throw PrepQualityResult.blocked(key);
                throw e;
            }
            results.add(PrepQualityResult.read(key, str(check.get("action")), view));
        }
        var preview = runPrep(user, clientIp, token, cid, engine, catalog, schema, "可视化数据准备预览:" + table,
                plan.sql(), PrepSqlCompiler.PREVIEW_ROWS);
        return Map.of("compiledSql", plan.sql(), "execution", preview, "qualityResults", results);
    }

    private Map<String, Object> runPrep(AuthenticatedUser user, String clientIp, String token, String cid,
            String engine, String catalog, String schema, String name, String sql, int limit)
    {
        if ("SPARK".equalsIgnoreCase(engine)) {
            var request = WorkspaceJson.MAPPER.createObjectNode().put("sql", sql).put("schema", nonBlank(schema, "default"))
                    .put("readOnly", true).put("limit", limit).put("timeoutSec", 30);
            return executeSparkSql(user, clientIp, request);
        }
        return bridge.executeSync(user.tenant(), user.account(), token, clientIp, user.identity().dedicatedEndpoint(),
                null, name, cid, engine, catalog, schema, sql, true, limit, 30_000L, true).toView();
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

    public Map<String, Object> triggerApprovedPipeline(AuthenticatedUser user, String clientIp, String pipelineId)
    {
        Map<String, Object> p = store.requirePipeline(user, pipelineId, "EDITOR");
        String spId = str(p.get("servicePrincipalId"));
        ApprovalService.requireApprovedPipeline(p, pipelineId);
        if (localTrinoOnly) {
            throw new WorkspaceApiException(503, "INGESTION_RUNNER_NOT_CONFIGURED", "本地 Trino 作业执行器不处理采集流水线，请配置企业执行器");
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
            String effectiveRunId = str(triggered.getOrDefault("dagRunId", runId));
            workspaceStore.audit(user.tenant(), user.account(), "INGESTION_TRIGGER", "ingestion", pipelineId, clientIp,
                    Map.of("airflowDagId", dagId, "airflowRunId", effectiveRunId, "servicePrincipalId", spId),
                    principalStore == null ? null : principalStore.findPrincipalIdForAccount(user.tenant(), user.account()),
                    user.account(),
                    str(p.get("approvedApprovalId")));
            return store.recordIngestionAirflowRun(user, pipelineId, dagId, effectiveRunId, "RUNNING",
                    "已按服务主体 " + spClientId + " 下发企业 Airflow 运行：" + effectiveRunId);
        }
        workspaceStore.audit(user.tenant(), user.account(), "INGESTION_TRIGGER", "ingestion", pipelineId, clientIp,
                Map.of("mode", "PROBE_SYNC", "servicePrincipalId", spId),
                principalStore == null ? null : principalStore.findPrincipalIdForAccount(user.tenant(), user.account()),
                user.account(),
                str(p.get("approvedApprovalId")));
        return probeIngestionPipeline(user, clientIp, pipelineId);
    }

    public Map<String, Object> syncIngestionPipelineStatus(AuthenticatedUser user, String pipelineId)
    {
        Map<String, Object> p = store.requirePipeline(user, pipelineId, "VIEWER");
        String dagId = str(p.get("lastAirflowDagId"));
        String runId = str(p.get("lastAirflowRunId"));
        if (airflow == null || !airflow.isEnabled() || dagId.isBlank() || runId.isBlank()) {
            return p;
        }
        Map<String, Object> remote = airflow.getDagRun(dagId, runId);
        String state = str(remote.get("state")).toLowerCase();
        String nextStatus = switch (state) {
            case "success" -> "HEALTHY";
            case "failed" -> "ERROR";
            case "queued", "running", "up_for_retry", "up_for_reschedule" -> "RUNNING";
            default -> str(p.get("status"));
        };
        String message = "Airflow 3 运行 " + runId + " 当前状态：" + state;
        return store.recordIngestionAirflowRun(user, pipelineId, dagId, runId, nextStatus, message);
    }
}
