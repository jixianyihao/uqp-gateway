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

    public List<Map<String, Object>> listExternalAirflowDags(AuthenticatedUser user, String search, int limit)
    {
        if (!io.uqp.workspace.support.RouteSupport.isTenantAdmin(user)) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "仅租户管理员或平台管理员可发现外部 Airflow DAG");
        }
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        List<Map<String, Object>> remote = airflow.listExternalDags(search, limit);
        Map<String, Map<String, String>> bound = store != null ? store.listBoundExternalDags() : Map.of();
        List<Map<String, Object>> out = new ArrayList<>(remote.size());
        for (Map<String, Object> item : remote) {
            Map<String, Object> copy = new LinkedHashMap<>(item);
            String dagId = str(item.get("dagId"));
            Map<String, String> owner = bound.get(dagId);
            if (owner != null) {
                copy.put("bound", true);
                boolean sameTenant = user.tenant().equals(owner.get("tenant"));
                copy.put("boundInCurrentTenant", sameTenant);
                if (sameTenant) {
                    copy.put("boundJobId", owner.get("jobId"));
                }
            }
            else {
                copy.put("bound", false);
                copy.put("boundInCurrentTenant", false);
            }
            out.add(copy);
        }
        return out;
    }

    public Map<String, Object> bindExternalAirflowDag(AuthenticatedUser user, String clientIp, JsonNode body)
    {
        if (!io.uqp.workspace.support.RouteSupport.isTenantAdmin(user)) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "仅租户管理员或平台管理员可纳管外部 Airflow DAG");
        }
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        String dagId = body.path("dagId").asText("").trim();
        if (!AirflowClient.isValidDagId(dagId) || airflow.isInternalUqpDag(dagId)) {
            throw WorkspaceApiException.badRequest("INVALID_EXTERNAL_DAG_ID", "请提供有效的外部 Airflow DAG ID");
        }
        Map<String, Object> detail = airflow.getExternalDagDetail(dagId);
        String name = body.path("name").asText("").trim();
        String desc = body.has("description") ? body.path("description").asText("") : str(detail.get("description"));
        String projectId = body.path("projectId").asText("").trim();
        Map<String, Object> bound = store.bindExternalAirflowDag(user, dagId, name, desc, projectId, detail);
        try {
            List<Map<String, Object>> runs = airflow.listExternalDagRuns(dagId, 20);
            store.syncExternalDagRuns(user.tenant(), str(bound.get("id")), str(bound.get("name")), dagId, runs);
        }
        catch (RuntimeException ignored) {
            // Initial run history sync is best-effort.
        }
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "AIRFLOW_DAG_BIND", "job", str(bound.get("id")), clientIp,
                    Map.of("externalDagId", dagId, "projectId", projectId));
        }
        return store.getJob(user, str(bound.get("id")), io.uqp.workspace.support.JobAccess.Action.VIEW);
    }

    public Map<String, Object> syncExternalAirflowDag(AuthenticatedUser user, String jobId)
    {
        Map<String, Object> job = store.getJob(user, jobId, io.uqp.workspace.support.JobAccess.Action.VIEW);
        if (!"AIRFLOW_EXTERNAL".equals(job.get("jobSource")) || str(job.get("externalDagId")).isBlank()) {
            throw WorkspaceApiException.badRequest("NOT_EXTERNAL_DAG_JOB", "该作业未绑定外部 Airflow DAG");
        }
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        String dagId = str(job.get("externalDagId"));
        Map<String, Object> detail = airflow.getExternalDagDetail(dagId);
        Map<String, Object> updated = store.updateExternalDagMeta(user, jobId, detail);
        int syncedRuns = 0;
        try {
            syncedRuns = store.syncExternalDagRuns(user.tenant(), jobId, str(updated.get("name")), dagId,
                    airflow.listExternalDagRuns(dagId, 30));
        }
        catch (RuntimeException ignored) {
            // Keep metadata sync successful even if runs endpoint temporarily fails.
        }
        Map<String, Object> out = new LinkedHashMap<>(updated);
        out.put("syncedRuns", syncedRuns);
        return out;
    }

    public Map<String, Object> setJobPaused(AuthenticatedUser user, String clientIp, String jobId, JsonNode body)
    {
        Map<String, Object> job = store.getJob(user, jobId, io.uqp.workspace.support.JobAccess.Action.VIEW);
        boolean canControl = Boolean.TRUE.equals(job.get("canManageAcl")) || io.uqp.workspace.support.RouteSupport.isTenantAdmin(user);
        if (!canControl) {
            throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "仅作业所有者或租户管理员可暂停或恢复调度");
        }
        if (!body.path("paused").isBoolean()) {
            throw WorkspaceApiException.badRequest("INVALID_PAUSED", "paused 必须是布尔值 true 或 false");
        }
        boolean paused = body.get("paused").booleanValue();
        String targetDagId = resolveTargetAirflowDagId(job);
        if (airflow != null && airflow.isEnabled() && !targetDagId.isBlank()) {
            airflow.setManagedOrExternalDagPaused(targetDagId, paused);
        }
        java.time.Instant updatedAt = store.updateJobEnabledFlag(user, jobId, !paused);
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "JOB_PAUSE_TOGGLE", "job", jobId, clientIp,
                    Map.of("paused", paused, "airflowDagId", targetDagId));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", jobId);
        out.put("dagId", targetDagId);
        out.put("isPaused", paused);
        out.put("enabled", !paused);
        if (updatedAt != null) {
            out.put("updatedAt", updatedAt);
        }
        return out;
    }

    private String resolveTargetAirflowDagId(Map<String, Object> job)
    {
        if ("AIRFLOW_EXTERNAL".equals(job.get("jobSource"))) {
            return str(job.get("externalDagId"));
        }
        String apr = str(job.get("approvedApprovalId"));
        String sha = str(job.get("approvedPayloadSha256"));
        if (!apr.isBlank() && sha.matches("[0-9a-f]{64}")) {
            return HostedRunSync.dagId(str(job.get("tenantId")), str(job.get("id")), apr, sha);
        }
        return "";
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
        if ("AIRFLOW_EXTERNAL".equals(job.get("jobSource"))) {
            return nativeAirflowBackfill(user, clientIp, jobId, job, request, preview);
        }
        if (jobRunPolicy.gitEnabled()) {
            // A backfill is always a dispatch of the published version. No path into personal preflight.
            if (job.get("approvedApprovalId") == null) throw EtlRelease.approvalRequired();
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
        return nativeAirflowBackfill(user, clientIp, jobId, job, request, preview);
    }

    private Map<String, Object> nativeAirflowBackfill(
            AuthenticatedUser user, String clientIp, String jobId, Map<String, Object> job, JsonNode body, boolean preview)
    {
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 3.4.1 调度服务，无法发起原生补数");
        }
        boolean external = "AIRFLOW_EXTERNAL".equals(job.get("jobSource"));
        String dagId = resolveTargetAirflowDagId(job);
        if (dagId.isBlank()) {
            throw EtlRelease.approvalRequired();
        }
        Integer offsetDays = null;
        if (!external) {
            if (str(job.get("scheduleCron")).isBlank()) {
                throw WorkspaceApiException.badRequest("BACKFILL_REQUIRES_SCHEDULE", "原生区间补数要求作业已配置定时 Cron 表达式");
            }
            // Ensure approved release & active service principal for managed jobs.
            EtlRelease release = jobRunPolicy.authorize(user, clientIp, job).dispatch();
            if (release == null) throw EtlRelease.approvalRequired();
            offsetDays = JobBusinessDate.offset(WorkspaceJson.MAPPER.valueToTree(release.tasks()));
        }
        LocalDate from = JobBusinessDate.tryParse(body.path("from").textValue());
        LocalDate to = JobBusinessDate.tryParse(body.path("to").textValue());
        if (from == null || to == null || to.isBefore(from) || to.isAfter(from.plusDays(30))) {
            throw WorkspaceApiException.badRequest("INVALID_BACKFILL_RANGE", "请使用 YYYY-MM-DD 格式，补跑起止日均包含在内，单次最多 31 天");
        }
        String reprocess = body.path("reprocessBehavior").asText("").trim().toLowerCase();
        if (reprocess.isEmpty()) {
            reprocess = body.path("failedOnly").asBoolean(false) ? "failed" : "none";
        }
        if (!List.of("none", "failed", "completed").contains(reprocess)) {
            throw WorkspaceApiException.badRequest("INVALID_REPROCESS_BEHAVIOR", "重跑策略仅支持 none、failed 或 completed");
        }
        int jobMaxConc = job.get("maxConcurrentRuns") instanceof Number n ? Math.max(1, n.intValue()) : 1;
        int requestedConc = body.path("maxActiveRuns").asInt(1);
        int maxActiveRuns = Math.max(1, Math.min(Math.min(requestedConc, 5), Math.max(1, jobMaxConc)));
        boolean runBackwards = body.path("runBackwards").asBoolean(false);
        String tzName = nonBlank(str(job.get("timezone")), "Asia/Shanghai");
        ZoneId zone;
        try {
            zone = ZoneId.of(tzName);
        }
        catch (DateTimeException invalid) {
            zone = ZoneId.of("Asia/Shanghai");
        }
        List<Map<String, Object>> days = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("businessDate", d.toString());
            day.put("status", "READY");
            days.add(day);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "AIRFLOW3_NATIVE");
        out.put("jobId", jobId);
        out.put("airflowDagId", dagId);
        out.put("timezone", zone.getId());
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("reprocessBehavior", reprocess);
        out.put("failedOnly", "failed".equals(reprocess));
        out.put("maxActiveRuns", maxActiveRuns);
        out.put("parallelism", maxActiveRuns);
        out.put("runBackwards", runBackwards);
        out.put("days", days);
        if (preview) {
            return out;
        }
        LocalDate scheduleFrom = offsetDays != null ? from.minusDays(offsetDays) : from;
        LocalDate scheduleTo = offsetDays != null ? to.minusDays(offsetDays) : to;
        String fromIso = scheduleFrom.atStartOfDay(zone).toInstant().toString();
        String toIso = scheduleTo.plusDays(1).atStartOfDay(zone).minusSeconds(1).toInstant().toString();
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("uqpJobId", jobId);
        conf.put("uqpTenant", user.tenant());
        Map<String, String> params = JobParameters.mergeOverrides(
                JobParameters.fromMap(job.get("parameters")), body.get("parameters"));
        if (!params.isEmpty()) {
            conf.put("parameters", params);
        }
        Map<String, Object> created = airflow.createBackfill(dagId, fromIso, toIso, reprocess, maxActiveRuns, runBackwards, conf);
        long afBackfillId = created.get("airflowBackfillId") instanceof Number n ? n.longValue() : 0L;
        Map<String, Object> saved = store.insertAirflowBackfill(
                user, jobId, dagId, afBackfillId, from, to, reprocess, maxActiveRuns, runBackwards,
                str(created.get("status")), conf);
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "JOB_BACKFILL", "job", jobId, clientIp,
                    Map.of("mode", "AIRFLOW3_NATIVE", "batchId", saved.get("batchId"), "airflowDagId", dagId,
                            "airflowBackfillId", afBackfillId, "from", from.toString(), "to", to.toString(),
                            "reprocessBehavior", reprocess, "maxActiveRuns", maxActiveRuns));
        }
        out.putAll(saved);
        out.put("airflowBackfill", created);
        return out;
    }

    public List<Map<String, Object>> listBackfills(AuthenticatedUser user, String jobId)
    {
        List<Map<String, Object>> merged = new ArrayList<>();
        List<Map<String, Object>> nativeBatches = store.listAirflowBackfills(user, jobId);
        for (Map<String, Object> batch : nativeBatches) {
            Map<String, Object> item = new LinkedHashMap<>(batch);
            if (airflow != null && airflow.isEnabled() && batch.get("airflowBackfillId") instanceof Number n
                    && !"COMPLETED".equals(batch.get("status")) && !"CANCELLED".equals(batch.get("status"))) {
                try {
                    Map<String, Object> live = airflow.getBackfill(n.longValue());
                    String liveStatus = str(live.get("status"));
                    if (!liveStatus.isBlank() && !liveStatus.equals(batch.get("status"))) {
                        store.updateAirflowBackfillStatus(user.tenant(), str(batch.get("batchId")), liveStatus);
                    }
                    item.put("status", liveStatus.isBlank() ? batch.get("status") : liveStatus);
                    item.put("isPaused", Boolean.TRUE.equals(live.get("isPaused")));
                    item.put("completedAt", live.get("completedAt"));
                }
                catch (RuntimeException ignored) {
                    // Best-effort live progress enrichment.
                }
            }
            merged.add(item);
        }
        if (jobRunPolicy.gitEnabled()) {
            merged.addAll(store.backfills().list(user, jobId));
        }
        return merged;
    }

    public Map<String, Object> controlBackfill(AuthenticatedUser user, String clientIp, String jobId, String backfillId, JsonNode body)
    {
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        store.prepareRun(user, jobId, true);
        Map<String, Object> batch = store.requireAirflowBackfill(user, jobId, backfillId);
        String action = body.path("action").asText("").trim().toLowerCase();
        long afId = batch.get("airflowBackfillId") instanceof Number n ? n.longValue() : 0L;
        Map<String, Object> remote = airflow.controlBackfill(afId, action);
        String nextStatus = "cancel".equals(action) ? "CANCELLED" : str(remote.get("status"));
        store.updateAirflowBackfillStatus(user.tenant(), str(batch.get("batchId")), nextStatus);
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "JOB_BACKFILL_CONTROL", "job", jobId, clientIp,
                    Map.of("batchId", batch.get("batchId"), "airflowBackfillId", afId, "action", action, "status", nextStatus));
        }
        Map<String, Object> out = new LinkedHashMap<>(batch);
        out.put("status", nextStatus);
        out.put("isPaused", Boolean.TRUE.equals(remote.get("isPaused")));
        out.put("completedAt", remote.get("completedAt"));
        return out;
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
        if ("AIRFLOW_EXTERNAL".equals(job.get("jobSource"))) {
            return runExternalAirflowJob(user, clientIp, jobId, job, normalizedTrigger, requestedDate, requestedParams);
        }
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
                boolean triggeredPerJob = false;
                String effectiveDagId = dagId;
                if (hosted) {
                    String perJobDagId = HostedRunSync.dagId(user.tenant(), jobId, release.approvalId(), release.payloadSha256());
                    Map<String, Object> factoryTriggered = airflow.tryTriggerHostedPerJobDag(perJobDagId, airflowRunId, conf);
                    if (factoryTriggered != null) {
                        polled = factoryTriggered;
                        effectiveDagId = perJobDagId;
                        triggeredPerJob = true;
                    }
                    else {
                        polled = airflow.submitHosted(dagId, airflowRunId, conf, waitMs);
                    }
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
                    tr.put("scheduler", triggeredPerJob ? "AIRFLOW3" : "AIRFLOW");
                    if (triggeredPerJob) tr.put("perJobHosted", true);
                    tr.put("airflowDagId", effectiveDagId);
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
                if (hosted && !Boolean.TRUE.equals(result.get("perJobHosted"))) {
                    HostedLogBinding.bindManual(dated, runId, release);
                    if (!airflowRunParams.isEmpty()) dated.put("parameters", airflowRunParams);
                }
                else if (hosted && Boolean.TRUE.equals(result.get("perJobHosted"))) {
                    dated.put("hosted", true);
                    dated.put("approvalId", release.approvalId());
                    dated.put("payloadSha256", release.payloadSha256());
                    dated.put("servicePrincipalClientId", release.clientId());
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
        if (parameters != null && !parameters.isEmpty()) {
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

    private Map<String, Object> runExternalAirflowJob(
            AuthenticatedUser user,
            String clientIp,
            String jobId,
            Map<String, Object> job,
            String triggerType,
            LocalDate requestedDate,
            JsonNode requestedParams)
    {
        if (airflow == null || !airflow.isEnabled()) {
            throw new WorkspaceApiException(503, "AIRFLOW_NOT_CONFIGURED", "未配置 Apache Airflow 调度服务");
        }
        String externalDagId = str(job.get("externalDagId"));
        if (externalDagId.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_EXTERNAL_DAG_ID", "外部 Airflow DAG 标识缺失");
        }
        Map<String, String> runParameters = JobParameters.mergeOverrides(
                JobParameters.fromMap(job.get("parameters")), requestedParams);
        String runId = store.insertJobRunStart(user, jobId, job, triggerType, false, null, requestedDate, null, runParameters);
        String airflowRunId = "uqp_" + runId;
        if (notifier != null) {
            notifier.onRunStarted(user.tenant(), jobId, runId, triggerType, "AIRFLOW_EXTERNAL");
        }
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("uqpRunId", runId);
        conf.put("uqpJobId", jobId);
        conf.put("uqpTenant", user.tenant());
        if (requestedDate != null) conf.put("businessDate", requestedDate.toString());
        if (!runParameters.isEmpty()) conf.put("parameters", runParameters);
        long t0Ns = System.nanoTime();
        Map<String, Object> tr = new LinkedHashMap<>();
        tr.put("taskName", str(job.get("name")));
        tr.put("scheduler", "AIRFLOW_EXTERNAL");
        tr.put("airflowDagId", externalDagId);
        tr.put("airflowRunId", airflowRunId);
        if (requestedDate != null) tr.put("businessDate", requestedDate.toString());
        try {
            Map<String, Object> remote = airflow.triggerExternalDagRun(externalDagId, airflowRunId, null, conf);
            String state = str(remote.getOrDefault("state", "queued")).toLowerCase();
            tr.put("airflowState", state);
            if (!str(remote.get("airflowUiUrl")).isBlank()) tr.put("airflowUiUrl", remote.get("airflowUiUrl"));
            boolean terminalOk = "success".equals(state);
            boolean terminalFail = "failed".equals(state);
            String status = terminalOk ? "SUCCEEDED" : (terminalFail ? "FAILED" : "RUNNING");
            tr.put("status", status);
            long dur = Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L);
            tr.put("durationMs", dur);
            if ("RUNNING".equals(status)) {
                store.updateJobRunProgress(user.tenant(), jobId, runId, dur, List.of(tr));
            }
            else {
                store.finishJobRun(user.tenant(), jobId, runId, status, dur, List.of(tr), terminalFail ? "外部 Airflow DAG 执行失败" : null);
                if (notifier != null) {
                    notifier.onRunTerminal(user.tenant(), jobId, runId, status, triggerType, "AIRFLOW_EXTERNAL", dur);
                }
            }
            if (workspaceStore != null) {
                workspaceStore.audit(user.tenant(), user.account(), "JOB_RUN", "job", jobId, clientIp,
                        Map.of("runId", runId, "status", status, "scheduler", "AIRFLOW_EXTERNAL", "externalDagId", externalDagId));
            }
            return store.getJobRun(user, runId);
        }
        catch (RuntimeException e) {
            long dur = Math.max(0L, (System.nanoTime() - t0Ns) / 1_000_000L);
            tr.put("status", "FAILED");
            tr.put("durationMs", dur);
            tr.put("error", JobLogRedactor.redact(nonBlank(e.getMessage(), "外部 Airflow DAG 触发失败")));
            store.finishJobRun(user.tenant(), jobId, runId, "FAILED", dur, List.of(tr), str(tr.get("error")));
            if (notifier != null) {
                notifier.onRunTerminal(user.tenant(), jobId, runId, "FAILED", triggerType, "AIRFLOW_EXTERNAL", dur);
            }
            throw e;
        }
    }

    Map<String, Object> getRunTimeline(AuthenticatedUser user, String runId)
    {
        var binding = store.timelineBinding(user, runId);
        if (binding != null) {
            var releases = approvalService == null ? null : approvalService.gitReleases();
            if (releases == null) {
                throw new WorkspaceApiException(503, "TIMELINE_UNAVAILABLE", "未配置 Airflow 3 节点查询");
            }
            var tasks = releases.taskTimeline(binding.dagId(), binding.dagRunId(), binding.origin(), binding.taskKeys());
            if (!binding.equals(store.timelineBinding(user, runId))) {
                throw new WorkspaceApiException(404, "RUN_NOT_FOUND", "运行记录不存在");
            }
            return Map.of("tasks", tasks);
        }
        var direct = store.directAirflowRunTarget(user, runId, false);
        if (direct == null || airflow == null || !airflow.isEnabled()) {
            return Map.of("tasks", List.of());
        }
        List<Map<String, Object>> instances = airflow.getAnyDagTaskInstances(direct.dagId(), direct.dagRunId());
        if (store.directAirflowRunTarget(user, runId, false) == null) {
            throw new WorkspaceApiException(404, "RUN_NOT_FOUND", "运行记录不存在");
        }
        List<Map<String, Object>> timeline = new ArrayList<>(instances.size());
        for (Map<String, Object> ti : instances) {
            String tid = str(ti.get("taskId"));
            String st = switch (str(ti.get("state")).toLowerCase()) {
                case "success" -> "SUCCEEDED";
                case "failed" -> "FAILED";
                case "skipped", "upstream_failed", "removed" -> "SKIPPED";
                case "running", "restarting" -> "RUNNING";
                default -> "QUEUED";
            };
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("taskKey", tid.startsWith("node_") ? tid.substring(5) : tid);
            item.put("status", st);
            item.put("attempts", ti.getOrDefault("tryNumber", 1));
            if (ti.get("durationSec") instanceof Number d) {
                item.put("durationMs", Math.max(0L, Math.round(d.doubleValue() * 1000.0)));
            }
            String startStr = str(ti.get("startDate"));
            if (!startStr.isBlank() && direct.origin() != null) {
                try {
                    long offsetMs = java.time.Duration.between(direct.origin(), java.time.Instant.parse(startStr)).toMillis();
                    if (offsetMs >= 0) item.put("offsetMs", offsetMs);
                }
                catch (Exception ignored) { }
            }
            timeline.add(item);
        }
        return Map.of("tasks", timeline);
    }

    public Map<String, Object> getRunAirflowLogs(AuthenticatedUser user, String runId)
    {
        var direct = store.directAirflowRunTarget(user, runId, true);
        if (direct != null) {
            if (airflow == null || !airflow.isEnabled()) {
                return Map.of("runId", runId, "enabled", false, "dagId", direct.dagId(),
                        "dagRunId", direct.dagRunId(), "cachedLog", "", "taskInstances", List.of());
            }
            Map<String, Object> logs = airflow.getAnyDagRunLogs(runId, direct.dagId(), direct.dagRunId());
            // Re-verify LOG permission after slow upstream fetch.
            store.directAirflowRunTarget(user, runId, true);
            return logs;
        }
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
