package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.api.SavedQueryParameters;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitReleaseService;
import io.uqp.workspace.domain.governance.HostedRelease;
import io.uqp.workspace.domain.governance.ScheduledRunRegistry;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.JobAccess;
import io.uqp.workspace.support.JobAccess.Action;
import io.uqp.workspace.support.PrepSqlCompiler;
import io.uqp.workspace.support.ResourceAclService;
import io.uqp.workspace.support.RouteSupport;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.ToIntFunction;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated repository for Data Engineering assets: Jobs, Job Runs, Visual Data Prep Flows, and Ingestion Pipelines.
 */
public final class EngineeringStore
{
    private final Jdbi jdbi;
    private final ResourceAclService acl;

    public EngineeringStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
        this.acl = new ResourceAclService(jdbi);
    }

    /* ==================== Jobs & Runs ==================== */

    BackfillStore backfills()
    {
        return new BackfillStore(jdbi);
    }

    RepairStore repairs()
    {
        return new RepairStore(jdbi);
    }

    public List<Map<String, Object>> listJobs(AuthenticatedUser user)
    {
        return jdbi.withHandle(h -> {
            List<Map<String, Object>> jobs = JobAccess.jobs(h, user, " ORDER BY j.updated_at DESC, j.id DESC")
                    .mapToMap().map(EngineeringStore::jobRow).list();
            attachRecentRuns(h, user.tenant(), jobs);
            return jobs;
        });
    }

    private static void attachRecentRuns(Handle h, String tenant, List<Map<String, Object>> jobs)
    {
        if (jobs.isEmpty()) {
            return;
        }
        List<String> jobIds = jobs.stream().map(j -> str(j.get("id"))).toList();
        Map<String, List<Map<String, Object>>> byJob = new LinkedHashMap<>();
        h.createQuery("""
                        SELECT id, job_id, status, trigger_type, duration_ms, started_at
                        FROM (
                            SELECT id, job_id, status, trigger_type, duration_ms, started_at,
                                   ROW_NUMBER() OVER (PARTITION BY job_id ORDER BY started_at DESC, id DESC) AS rn
                            FROM ws_job_run
                            WHERE tenant = :t AND job_id IN (<ids>)
                        ) ranked
                        WHERE rn <= 5
                        ORDER BY job_id, started_at DESC, id DESC
                        """)
                .bind("t", tenant)
                .bindList("ids", jobIds)
                .mapToMap()
                .forEach(r -> {
                    String jid = str(r.get("job_id"));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", r.get("id"));
                    item.put("status", r.get("status"));
                    item.put("triggerType", r.get("trigger_type"));
                    item.put("durationMs", r.get("duration_ms"));
                    item.put("startedAt", toInstant(r.get("started_at")));
                    byJob.computeIfAbsent(jid, ignored -> new java.util.ArrayList<>()).add(item);
                });
        for (Map<String, Object> job : jobs) {
            job.put("recentRuns", byJob.getOrDefault(str(job.get("id")), List.of()));
        }
    }

    public Map<String, Object> cloneJob(AuthenticatedUser user, String id, String customName)
    {
        return jdbi.inTransaction(h -> {
            Map<String, Object> src = jobRow(JobAccess.requireJob(h, user, id, Action.EDIT));
            if ("AIRFLOW_EXTERNAL".equals(src.get("jobSource"))) {
                throw WorkspaceApiException.badRequest("EXTERNAL_DAG_NOT_CLONEABLE", "外部纳管的 Airflow DAG 不可克隆为托管作业");
            }
            String baseName = str(src.get("name"));
            String cloneName = (customName != null && !customName.isBlank()) ? customName.trim() : baseName + "（副本）";
            if (cloneName.length() > 200) {
                cloneName = cloneName.substring(0, 200);
            }
            var node = WorkspaceJson.MAPPER.createObjectNode();
            node.put("name", cloneName);
            node.put("description", str(src.get("description")));
            node.put("scheduleCron", str(src.get("scheduleCron")));
            node.put("timezone", nonBlank(str(src.get("timezone")), "Asia/Shanghai"));
            node.put("enabled", false);
            node.put("favorite", false);
            node.put("maxRetries", src.get("maxRetries") instanceof Number n ? n.intValue() : 0);
            node.put("timeoutSec", src.get("timeoutSec") instanceof Number n ? n.intValue() : 300);
            node.put("maxConcurrentRuns", src.get("maxConcurrentRuns") instanceof Number n ? n.intValue() : 1);
            node.put("queueEnabled", !Boolean.FALSE.equals(src.get("queueEnabled")));
            if (src.get("durationThresholdSec") instanceof Number n) {
                node.put("durationThresholdSec", n.intValue());
            }
            node.set("tags", WorkspaceJson.MAPPER.valueToTree(src.getOrDefault("tags", List.of())));
            node.set("tasks", WorkspaceJson.MAPPER.valueToTree(src.getOrDefault("tasks", List.of())));
            node.set("parameters", WorkspaceJson.MAPPER.valueToTree(src.getOrDefault("parameters", Map.of())));
            node.set("notifications", WorkspaceJson.MAPPER.valueToTree(src.getOrDefault("notifications", Map.of())));
            node.set("triggerConfig", WorkspaceJson.MAPPER.valueToTree(src.getOrDefault("triggerConfig", Map.of())));
            return insertJob(h, user, node);
        });
    }

    public List<Map<String, Object>> listUnifiedPipelines(AuthenticatedUser user)
    {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> f : listPrepFlows(user)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", f.get("id"));
            p.put("name", f.get("name"));
            p.put("description", f.get("description"));
            p.put("pipelineType", "ETL");
            p.put("owner", f.get("owner"));
            p.put("favorite", f.get("favorite"));
            p.put("status", Boolean.TRUE.equals(f.get("certified")) ? "CERTIFIED" : "READY");
            p.put("sourceSummary", String.join(".", java.util.stream.Stream.of(
                    str(f.get("sourceCatalog")), str(f.get("sourceSchema")), str(f.get("sourceTable")))
                    .filter(s -> !s.isBlank()).toList()));
            p.put("targetSummary", "");
            p.put("scheduleCron", "");
            p.put("stepCount", f.get("steps") instanceof JsonNode n && n.isArray() ? n.size() : 0);
            p.put("compiledSql", f.get("compiledSql"));
            p.put("steps", f.get("steps"));
            p.put("updatedAt", f.get("updatedAt"));
            out.add(p);
        }
        for (Map<String, Object> ing : listIngestionPipelines(user)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", ing.get("id"));
            p.put("name", ing.get("name"));
            p.put("description", ing.get("description"));
            p.put("pipelineType", "INGESTION");
            p.put("connectorType", ing.get("connectorType"));
            p.put("owner", ing.get("owner"));
            p.put("favorite", false);
            p.put("status", ing.getOrDefault("status", "READY"));
            p.put("sourceSummary", str(ing.get("connectorType")));
            p.put("targetSummary", String.join(".", java.util.stream.Stream.of(
                    str(ing.get("targetCatalog")), str(ing.get("targetSchema")), str(ing.get("targetTable")))
                    .filter(s -> !s.isBlank()).toList()));
            p.put("scheduleCron", ing.getOrDefault("scheduleCron", ""));
            p.put("lastRunAt", ing.get("lastRunAt"));
            p.put("lastAirflowDagId", ing.getOrDefault("lastAirflowDagId", ""));
            p.put("lastAirflowRunId", ing.getOrDefault("lastAirflowRunId", ""));
            p.put("approvedApprovalId", ing.get("approvedApprovalId"));
            p.put("servicePrincipalId", ing.get("servicePrincipalId"));
            p.put("updatedAt", ing.get("updatedAt"));
            out.add(p);
        }
        out.sort((a, b) -> str(b.get("updatedAt")).compareTo(str(a.get("updatedAt"))));
        return out;
    }

    public Map<String, Object> getJob(AuthenticatedUser user, String id, Action action)
    {
        return jdbi.withHandle(h -> jobRow(JobAccess.requireJob(h, user, id, action)));
    }

    public static Map<String, Object> jobForReview(Handle h, AuthenticatedUser user, String id)
    {
        return jobRow(JobAccess.requireJob(h, user, id, Action.EDIT));
    }

    public Map<String, Object> requirePublishableJob(AuthenticatedUser user, String id)
    {
        return requirePublishable(getJob(user, id, Action.EDIT));
    }

    private static Map<String, Object> requirePublishable(Map<String, Object> job)
    {
        if (!Boolean.TRUE.equals(job.get("canRun"))) {
            throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "发布作业需同时具备编辑和运行权限");
        }
        if (QuerySchedule.matches(job) && !Boolean.TRUE.equals(job.get("enabled"))) {
            throw new WorkspaceApiException(409, "SCHEDULE_PAUSED", "查询调度已暂停，请先恢复计划再提交发布");
        }
        return job;
    }

    /** Recheck after external table validation, under the same job lock as the approval insert. */
    public static Map<String, Object> lockReleaseCandidate(Handle h, AuthenticatedUser user, Map<String, Object> checked)
    {
        var row = JobAccess.lockJob(h, user, str(checked.get("id")), Action.EDIT);
        if (QuerySchedule.matches(checked)) {
            var current = requirePublishable(jobRow(row));
            if (!Objects.equals(current.get("updatedAt"), checked.get("updatedAt"))
                    || !QuerySchedule.matches(current) || !EtlRelease.definitionHash(current).equals(EtlRelease.definitionHash(checked))) {
                throw new WorkspaceApiException(409, "SCHEDULE_CHANGED", "调度计划已变更，请刷新后重新提交发布");
            }
        }
        return row;
    }

    Map<String, Object> prepareRun(AuthenticatedUser user, String id, boolean enterprise)
    {
        return jdbi.withHandle(h -> runRow(JobAccess.requireJob(h, user, id, enterprise ? Action.DISPATCH : Action.RUN)));
    }

    /** One consistent read. The current job pointer, not approval history, selects the live release. */
    static List<HostedRelease> hostedReleases(Jdbi db, String tenant, String client, String dag)
    {
        return db.withHandle(h -> hostedReleases(h, tenant, client, dag, null));
    }

    static List<HostedRelease> hostedReleases(Handle h, String tenant, String client, String dag, String lockJob)
    {
        var query = h.createQuery("""
                        SELECT j.*, a.payload_json AS release_payload
                        FROM ws_job j
                        JOIN ws_approval a ON a.tenant=j.tenant AND a.id=j.approved_approval_id
                          AND a.payload_sha256=j.approved_payload_sha256 AND a.kind='ETL_RELEASE'
                          AND a.status='EXECUTED' AND a.git_job_id IS NULL
                        JOIN ws_principal p ON p.tenant=j.tenant AND p.id=j.service_principal_id
                          AND p.kind='SERVICE_PRINCIPAL' AND p.status='ACTIVE' AND p.oauth_client_id=:client
                        WHERE j.tenant=:tenant AND NOT EXISTS (
                            SELECT 1 FROM ws_principal other
                            WHERE other.tenant=p.tenant AND other.oauth_client_id=p.oauth_client_id AND other.id<>p.id
                              AND other.kind='SERVICE_PRINCIPAL' AND other.status='ACTIVE')
                        """ + (lockJob == null ? " ORDER BY j.id" : " AND j.id=:job FOR UPDATE OF j, a, p"))
                .bind("tenant", tenant).bind("client", client);
        if (lockJob != null) query.bind("job", lockJob);
        return query
                .mapToMap().stream()
                .flatMap(row -> HostedRelease.verify(runRow(row), str(row.get("release_payload")), client, dag).stream())
                .toList();
    }

    // Internal use only. The definition is needed to verify the release, never returned to the operator.
    private static Map<String, Object> runRow(Map<String, Object> row)
    {
        Map<String, Object> job = jobRow(row);
        if (row.get("approved_approval_id") != null) {
            job.put("tasks", parseJsonOr(row.get("tasks_json"), List.of()));
        }
        return job;
    }

    public Map<String, Object> bindExternalAirflowDag(
            AuthenticatedUser user,
            String dagId,
            String name,
            String description,
            String projectId,
            Map<String, Object> dagDetail)
    {
        if (!RouteSupport.isTenantAdmin(user)) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "仅租户管理员或平台管理员可纳管外部 Airflow DAG");
        }
        if (!AirflowClient.isValidDagId(dagId)) {
            throw WorkspaceApiException.badRequest("INVALID_EXTERNAL_DAG_ID", "外部 Airflow DAG ID 无效");
        }
        String displayName = requireName((name == null || name.isBlank()) ? dagId : name, "作业名称");
        String desc = description == null ? String.valueOf(dagDetail.getOrDefault("description", "")) : description;
        String rawSchedule = String.valueOf(dagDetail.getOrDefault("schedule", ""));
        String schedule = rawSchedule.length() > 64 ? rawSchedule.substring(0, 64) : rawSchedule;
        boolean enabled = !Boolean.TRUE.equals(dagDetail.get("isPaused"));
        int maxConc = dagDetail.get("maxActiveRuns") instanceof Number n ? clamp(n.intValue(), 1, 20) : 1;
        Map<String, Object> extractedAssets = extractExternalAssetTriggerConfig(user.tenant(), dagDetail);
        String id = newId("job");
        Instant now = Instant.now();
        try {
            return jdbi.inTransaction(h -> {
                if (projectId != null && !projectId.isBlank()) {
                    String trimmedPid = projectId.trim();
                    boolean exists = h.createQuery("SELECT EXISTS (SELECT 1 FROM ws_job_project WHERE tenant=:t AND project_id=:pid)")
                            .bind("t", user.tenant()).bind("pid", trimmedPid).mapTo(Boolean.class).one();
                    if (!exists) {
                        throw WorkspaceApiException.notFound("指定的项目不存在或不属于当前租户");
                    }
                    boolean member = h.createQuery("SELECT EXISTS (SELECT 1 FROM ws_job_project_member WHERE tenant=:t AND project_id=:pid AND account=:actor)")
                            .bind("t", user.tenant()).bind("pid", trimmedPid).bind("actor", user.account()).mapTo(Boolean.class).one();
                    if (!member) {
                        throw WorkspaceApiException.forbidden("PROJECT_MEMBERSHIP_REQUIRED", "仅项目成员可将外部 Airflow DAG 绑定到该项目");
                    }
                }
                boolean taken = h.createQuery("SELECT EXISTS (SELECT 1 FROM ws_job WHERE external_dag_id = :dag)")
                        .bind("dag", dagId).mapTo(Boolean.class).one();
                if (taken) {
                    throw new WorkspaceApiException(409, "EXTERNAL_DAG_ALREADY_BOUND",
                            "外部 Airflow DAG [" + dagId + "] 已被纳管，禁止重复绑定");
                }
                @SuppressWarnings("unchecked")
                List<String> tags = dagDetail.get("tags") instanceof List<?> rawTags
                        ? rawTags.stream().map(String::valueOf).filter(s -> !s.isBlank()).limit(20).toList()
                        : List.of("airflow-external");
                h.createUpdate("""
                                INSERT INTO ws_job (id, tenant, name, description, owner, schedule_cron, timezone, enabled, favorite,
                                                    max_retries, timeout_sec, tags_json, tasks_json, parameters_json, notifications_json,
                                                    trigger_config_json, max_concurrent_runs, queue_enabled, project_id,
                                                    job_source, external_dag_id, external_dag_meta_json, created_at, updated_at)
                                VALUES (:id, :t, :name, :desc, :owner, :cron, 'Asia/Shanghai', :en, false,
                                        0, 3600, :tags, '[]', '{}', '{}',
                                        :trig, :maxConc, true, :pid,
                                        'AIRFLOW_EXTERNAL', :extDag, :extMeta, :now, :now)
                                """)
                        .bind("id", id).bind("t", user.tenant()).bind("name", displayName)
                        .bind("desc", desc).bind("owner", user.account())
                        .bind("cron", schedule).bind("en", enabled)
                        .bind("tags", WorkspaceJson.write(tags))
                        .bind("trig", WorkspaceJson.write(extractedAssets))
                        .bind("maxConc", maxConc)
                        .bind("pid", (projectId == null || projectId.isBlank()) ? null : projectId.trim())
                        .bind("extDag", dagId)
                        .bind("extMeta", WorkspaceJson.write(dagDetail))
                        .bind("now", ts(now)).execute();
                return jobRow(JobAccess.requireJob(h, user, id, Action.EDIT));
            });
        }
        catch (org.jdbi.v3.core.statement.UnableToExecuteStatementException dup) {
            if (dup.getCause() != null && dup.getCause().getMessage() != null
                    && dup.getCause().getMessage().contains("uq_ws_job_external_dag")) {
                throw new WorkspaceApiException(409, "EXTERNAL_DAG_ALREADY_BOUND",
                        "外部 Airflow DAG [" + dagId + "] 已被纳管，禁止重复绑定");
            }
            throw dup;
        }
    }

    public Map<String, Object> updateExternalDagMeta(AuthenticatedUser user, String jobId, Map<String, Object> dagDetail)
    {
        return jdbi.inTransaction(h -> {
            Map<String, Object> existing = JobAccess.lockJob(h, user, jobId, Action.VIEW);
            if (!"AIRFLOW_EXTERNAL".equals(existing.get("job_source"))) {
                throw WorkspaceApiException.badRequest("NOT_EXTERNAL_DAG_JOB", "该作业不是外部 Airflow DAG 绑定作业");
            }
            String schedule = String.valueOf(dagDetail.getOrDefault("schedule", str(existing.get("schedule_cron"))));
            if (schedule.length() > 64) schedule = schedule.substring(0, 64);
            boolean enabled = !Boolean.TRUE.equals(dagDetail.get("isPaused"));
            Map<String, Object> assets = extractExternalAssetTriggerConfig(user.tenant(), dagDetail);
            h.createUpdate("""
                            UPDATE ws_job
                            SET schedule_cron = :cron,
                                enabled = :en,
                                external_dag_meta_json = :meta,
                                trigger_config_json = CASE WHEN :hasAssets THEN :trig ELSE trigger_config_json END,
                                updated_at = GREATEST(clock_timestamp(), updated_at + INTERVAL '1 microsecond')
                            WHERE tenant = :t AND id = :id
                            """)
                    .bind("cron", schedule).bind("en", enabled)
                    .bind("meta", WorkspaceJson.write(dagDetail))
                    .bind("hasAssets", !assets.isEmpty())
                    .bind("trig", WorkspaceJson.write(assets))
                    .bind("t", user.tenant()).bind("id", jobId).execute();
            return jobRow(JobAccess.requireJob(h, user, jobId, Action.VIEW));
        });
    }

    public Instant updateJobEnabledFlag(AuthenticatedUser user, String jobId, boolean enabled)
    {
        return jdbi.inTransaction(h -> {
            JobAccess.lockJob(h, user, jobId, Action.VIEW);
            return h.createQuery("""
                            UPDATE ws_job SET enabled = :en,
                                updated_at = GREATEST(clock_timestamp(), updated_at + INTERVAL '1 microsecond')
                            WHERE tenant = :t AND id = :id
                            RETURNING updated_at
                            """).bind("en", enabled).bind("t", user.tenant()).bind("id", jobId)
                    .map((rs, ctx) -> toInstant(rs.getObject(1))).one();
        });
    }

    /** Returns map of bound externalDagId -> tenant/jobId (callers MUST hide other tenants' jobId). */
    public Map<String, Map<String, String>> listBoundExternalDags()
    {
        return jdbi.withHandle(h -> {
            Map<String, Map<String, String>> out = new LinkedHashMap<>();
            h.createQuery("SELECT id, tenant, external_dag_id FROM ws_job WHERE external_dag_id IS NOT NULL")
                    .mapToMap().forEach(r -> out.put(
                            str(r.get("external_dag_id")),
                            Map.of("jobId", str(r.get("id")), "tenant", str(r.get("tenant")))));
            return out;
        });
    }

    public int syncExternalDagRuns(String tenant, String jobId, String jobName, String externalDagId, List<Map<String, Object>> remoteRuns)
    {
        if (remoteRuns == null || remoteRuns.isEmpty()) {
            return 0;
        }
        int[] synced = {0};
        jdbi.useTransaction(h -> {
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:j FOR UPDATE")
                    .bind("t", tenant).bind("j", jobId).mapTo(String.class).findOne().isEmpty()) {
                return;
            }
            for (Map<String, Object> r : remoteRuns) {
                String dagRunId = str(r.get("dagRunId"));
                String afState = str(r.get("state")).toLowerCase(Locale.ROOT);
                if (dagRunId.isBlank() || afState.isBlank()) continue;
                String status = switch (afState) {
                    case "success" -> "SUCCEEDED";
                    case "failed" -> "FAILED";
                    case "queued", "running", "up_for_retry", "restarting" -> "RUNNING";
                    default -> "RUNNING";
                };
                String runType = str(r.get("runType"));
                String trigger = dagRunId.startsWith("backfill__") || "backfill".equalsIgnoreCase(runType) ? "BACKFILL"
                        : dagRunId.startsWith("asset_triggered__") || "asset_triggered".equalsIgnoreCase(runType) ? "ASSET"
                        : dagRunId.startsWith("scheduled__") || "scheduled".equalsIgnoreCase(runType) ? "SCHEDULED" : "MANUAL";
                Instant start = parseInstantSafe(str(r.get("startDate")), Instant.now());
                Instant end = ("SUCCEEDED".equals(status) || "FAILED".equals(status))
                        ? parseInstantSafe(str(r.get("endDate")), start) : null;
                long durMs = end != null ? Math.max(0L, java.time.Duration.between(start, end).toMillis()) : 0L;
                String localRunId = dagRunId.startsWith("uqp_run-")
                        ? dagRunId.substring(4)
                        : HostedRunSync.runId(tenant, jobId, externalDagId, dagRunId);
                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("taskName", jobName);
                tr.put("scheduler", "AIRFLOW_EXTERNAL");
                tr.put("airflowDagId", externalDagId);
                tr.put("airflowRunId", dagRunId);
                tr.put("airflowState", afState);
                tr.put("status", status);
                tr.put("durationMs", durMs);
                if (!str(r.get("airflowUiUrl")).isBlank()) tr.put("airflowUiUrl", str(r.get("airflowUiUrl")));
                String receiptJson = WorkspaceJson.write(List.of(tr));
                var existing = h.createQuery("SELECT status FROM ws_job_run WHERE tenant=:t AND job_id=:j AND id=:id")
                        .bind("t", tenant).bind("j", jobId).bind("id", localRunId).mapTo(String.class).findOne().orElse(null);
                if (existing == null) {
                    h.createUpdate("""
                                    INSERT INTO ws_job_run (id, tenant, job_id, job_name, trigger_type, triggered_by,
                                        status, started_at, finished_at, duration_ms, task_results_json)
                                    VALUES (:id, :t, :j, :name, :trig, 'airflow', :st, :start, :finish, :dur, :tr)
                                    ON CONFLICT (id) DO NOTHING
                                    """)
                            .bind("id", localRunId).bind("t", tenant).bind("j", jobId).bind("name", jobName)
                            .bind("trig", trigger).bind("st", status)
                            .bind("start", ts(start)).bind("finish", end == null ? null : ts(end))
                            .bind("dur", durMs).bind("tr", receiptJson).execute();
                    refreshSummary(h, tenant, jobId, localRunId);
                    synced[0]++;
                }
                else if ("RUNNING".equals(existing) && end != null) {
                    h.createUpdate("""
                                    UPDATE ws_job_run SET status=:st, finished_at=:finish, duration_ms=:dur, task_results_json=:tr
                                    WHERE tenant=:t AND job_id=:j AND id=:id AND status='RUNNING'
                                    """)
                            .bind("st", status).bind("finish", ts(end)).bind("dur", durMs).bind("tr", receiptJson)
                            .bind("t", tenant).bind("j", jobId).bind("id", localRunId).execute();
                    refreshSummary(h, tenant, jobId, localRunId);
                    synced[0]++;
                }
            }
        });
        return synced[0];
    }

    private static Instant parseInstantSafe(String text, Instant fallback)
    {
        if (text == null || text.isBlank()) return fallback;
        try {
            return Instant.parse(text.trim());
        }
        catch (Exception ignored) {
            return fallback;
        }
    }

    private static Map<String, Object> extractExternalAssetTriggerConfig(String tenant, Map<String, Object> dagDetail)
    {
        Set<String> outputs = new LinkedHashSet<>();
        String prefix = "uqp://" + tenant + "/table/";
        if (dagDetail.get("tasks") instanceof List<?> tasks) {
            for (Object obj : tasks) {
                if (obj instanceof Map<?, ?> tm && tm.get("outlets") instanceof List<?> outlets) {
                    for (Object o : outlets) {
                        String uri = String.valueOf(o).trim();
                        if (uri.startsWith(prefix)) {
                            String fqn = uri.substring(prefix.length()).trim();
                            if (fqn.matches("[a-z0-9_]{1,64}(?:\\.[a-z0-9_]{1,64}){1,2}")) {
                                outputs.add(fqn);
                            }
                        }
                    }
                }
            }
        }
        if (outputs.isEmpty()) return Map.of();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("assetOutputs", List.copyOf(outputs));
        return cfg;
    }

    /* ==================== Native Airflow 3 Backfill Ledger ==================== */

    public Map<String, Object> insertAirflowBackfill(
            AuthenticatedUser user,
            String jobId,
            String airflowDagId,
            long airflowBackfillId,
            LocalDate fromDate,
            LocalDate toDate,
            String reprocessBehavior,
            int maxActiveRuns,
            boolean runBackwards,
            String status,
            Map<String, Object> conf)
    {
        String id = newId("abf");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_airflow_backfill (id, tenant, job_id, airflow_dag_id, airflow_backfill_id,
                            from_date, to_date, reprocess_behavior, max_active_runs, run_backwards, status,
                            triggered_by, conf_json, created_at, updated_at)
                        VALUES (:id, :t, :job, :dag, :afId, :from, :to, :rep, :conc, :back, :st, :by, :conf, :now, :now)
                        """)
                .bind("id", id).bind("t", user.tenant()).bind("job", jobId).bind("dag", airflowDagId)
                .bind("afId", airflowBackfillId).bind("from", fromDate).bind("to", toDate)
                .bind("rep", reprocessBehavior).bind("conc", clamp(maxActiveRuns, 1, 5))
                .bind("back", runBackwards).bind("st", nonBlank(status, "RUNNING"))
                .bind("by", user.account()).bind("conf", WorkspaceJson.write(conf == null ? Map.of() : conf))
                .bind("now", ts(now)).execute());
        return requireAirflowBackfill(user, jobId, id);
    }

    public List<Map<String, Object>> listAirflowBackfills(AuthenticatedUser user, String jobId)
    {
        return jdbi.withHandle(h -> {
            JobAccess.requireJob(h, user, jobId, Action.VIEW);
            return h.createQuery("""
                            SELECT * FROM ws_airflow_backfill
                            WHERE tenant = :t AND job_id = :job
                            ORDER BY created_at DESC LIMIT 30
                            """).bind("t", user.tenant()).bind("job", jobId)
                    .mapToMap().map(EngineeringStore::airflowBackfillRow).list();
        });
    }

    public Map<String, Object> requireAirflowBackfill(AuthenticatedUser user, String jobId, String idOrAfId)
    {
        return jdbi.withHandle(h -> {
            JobAccess.requireJob(h, user, jobId, Action.VIEW);
            var byId = h.createQuery("SELECT * FROM ws_airflow_backfill WHERE tenant=:t AND job_id=:job AND id=:id")
                    .bind("t", user.tenant()).bind("job", jobId).bind("id", idOrAfId)
                    .mapToMap().map(EngineeringStore::airflowBackfillRow).findOne();
            if (byId.isPresent()) return byId.get();
            if (idOrAfId != null && idOrAfId.matches("\\d+")) {
                return h.createQuery("SELECT * FROM ws_airflow_backfill WHERE tenant=:t AND job_id=:job AND airflow_backfill_id=:afId")
                        .bind("t", user.tenant()).bind("job", jobId).bind("afId", Long.parseLong(idOrAfId))
                        .mapToMap().map(EngineeringStore::airflowBackfillRow).findOne()
                        .orElseThrow(() -> WorkspaceApiException.notFound("未找到该原生补数批次"));
            }
            throw WorkspaceApiException.notFound("未找到该原生补数批次");
        });
    }

    public void updateAirflowBackfillStatus(String tenant, String id, String status)
    {
        jdbi.useHandle(h -> h.createUpdate("""
                        UPDATE ws_airflow_backfill SET status = :st, updated_at = NOW()
                        WHERE tenant = :t AND id = :id
                        """).bind("st", status).bind("t", tenant).bind("id", id).execute());
    }

    record DirectAirflowRunTarget(String runId, String dagId, String dagRunId, Instant origin, boolean external) {}

    DirectAirflowRunTarget directAirflowRunTarget(AuthenticatedUser user, String runId, boolean requireLogGrant)
    {
        return jdbi.withHandle(h -> {
            var row = visibleRun(h, user, runId);
            if (requireLogGrant && !Boolean.TRUE.equals(row.get("log_allowed"))) {
                throw WorkspaceApiException.forbidden("JOB_LOG_FORBIDDEN", "未获授权查看此作业的日志");
            }
            String jobId = str(row.get("job_id"));
            var jobRow = h.createQuery("SELECT job_source, external_dag_id FROM ws_job WHERE tenant=:t AND id=:j")
                    .bind("t", user.tenant()).bind("j", jobId).mapToMap().findOne().orElse(Map.of());
            boolean external = "AIRFLOW_EXTERNAL".equals(jobRow.get("job_source"));
            String boundDag = str(jobRow.get("external_dag_id"));
            JsonNode tasks = taskResults(row);
            for (JsonNode task : tasks) {
                String dagId = task.path("airflowDagId").asText("");
                String dagRunId = task.path("airflowRunId").asText("");
                if (dagId.isBlank() || dagRunId.isBlank()) continue;
                if (external && boundDag.equals(dagId)) {
                    return new DirectAirflowRunTarget(runId, dagId, dagRunId, toInstant(row.get("started_at")), true);
                }
                if (!requireLogGrant && !external && dagId.matches("uqp_[0-9a-f]{32}")
                        && (task.path("perJobHosted").booleanValue() || task.path("hosted").booleanValue())) {
                    return new DirectAirflowRunTarget(runId, dagId, dagRunId, toInstant(row.get("started_at")), false);
                }
            }
            return null;
        });
    }

    private static Map<String, Object> airflowBackfillRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("batchId", r.get("id"));
        m.put("mode", "AIRFLOW3_NATIVE");
        m.put("jobId", r.get("job_id"));
        m.put("airflowDagId", r.get("airflow_dag_id"));
        m.put("airflowBackfillId", r.get("airflow_backfill_id"));
        m.put("from", String.valueOf(r.get("from_date")));
        m.put("to", String.valueOf(r.get("to_date")));
        m.put("reprocessBehavior", r.get("reprocess_behavior"));
        m.put("failedOnly", "failed".equals(r.get("reprocess_behavior")));
        m.put("maxActiveRuns", r.get("max_active_runs"));
        m.put("parallelism", r.get("max_active_runs"));
        m.put("runBackwards", Boolean.TRUE.equals(r.get("run_backwards")));
        m.put("status", r.get("status"));
        m.put("triggeredBy", r.get("triggered_by"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    public Map<String, Object> createJob(AuthenticatedUser user, JsonNode body)
    {
        return jdbi.inTransaction(h -> insertJob(h, user, body));
    }

    private static String jobCron(JsonNode body)
    {
        String cron = body.path("scheduleCron").asText("");
        if (cron.length() > 64 || cron.indexOf(0) >= 0) {
            throw WorkspaceApiException.badRequest("INVALID_JOB_CRON", "Cron 表达式不能超过 64 个字符或包含空字符");
        }
        return cron;
    }

    private static String jobTasks(JsonNode tasks)
    {
        if (tasks == null) return "[]";
        JobGraph.parse(tasks);
        JobBusinessDate.offset(tasks);
        QualityBinding.validateDraft(tasks);
        return WorkspaceJson.write(tasks);
    }

    private static String normalizedNotificationsJson(JsonNode node)
    {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "{}";
        }
        if (!node.isObject()) {
            throw WorkspaceApiException.badRequest("INVALID_JOB_NOTIFICATIONS", "告警通知配置必须是 JSON 对象");
        }
        String webhook = node.path("webhookUrl").asText("").trim();
        if (!webhook.isEmpty()) {
            if (webhook.length() > 1024) {
                throw WorkspaceApiException.badRequest("INVALID_WEBHOOK_URL", "告警 Webhook URL 长度不能超过 1024 字符");
            }
            try {
                var uri = java.net.URI.create(webhook);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null) {
                    throw WorkspaceApiException.badRequest("INVALID_WEBHOOK_URL", "告警 Webhook URL 须为合法的 http/https 地址且不含凭据");
                }
            }
            catch (IllegalArgumentException invalid) {
                throw WorkspaceApiException.badRequest("INVALID_WEBHOOK_URL", "告警 Webhook URL 格式不合法");
            }
        }
        return WorkspaceJson.write(node);
    }

    private static Map<String, Object> insertJob(Handle h, AuthenticatedUser user, JsonNode body)
    {
        String tenant = user.tenant();
        String owner = user.account();
        String name = requireName(body.path("name").asText(""), "作业名称");
        String id = newId("job");
        Instant now = Instant.now();
        Integer durThreshold = body.hasNonNull("durationThresholdSec")
                ? clamp(body.path("durationThresholdSec").asInt(0), 10, 86400) : null;
        Map<String, String> normalizedParams = JobParameters.normalize(body.get("parameters"));
        String tasksJson = jobTasks(body.get("tasks"));
        JobParameters.validateTasks(body.get("tasks"), normalizedParams);
        String cron = jobCron(body);
        JobAssets.Spec assetSpec = JobAssets.parse(body.get("triggerConfig"));
        JobAssets.validateWithSchedule(assetSpec, cron);
        String notifsJson = normalizedNotificationsJson(body.get("notifications"));
        h.createUpdate("""
                        INSERT INTO ws_job (id, tenant, name, description, owner, schedule_cron, timezone, enabled, favorite, max_retries, timeout_sec,
                                            tags_json, tasks_json, parameters_json, notifications_json, trigger_config_json,
                                            max_concurrent_runs, queue_enabled, duration_threshold_sec, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :cron, :tz, :en, :fav, :ret, :to,
                                :tags, :tasks, :params, :notifs, :trig, :maxConc, :qEn, :durTh, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("cron", cron)
                .bind("tz", nonBlank(body.path("timezone").asText(""), "Asia/Shanghai"))
                .bind("en", body.path("enabled").asBoolean(true))
                .bind("fav", body.path("favorite").asBoolean(false))
                .bind("ret", clamp(body.path("maxRetries").asInt(0), 0, 5))
                .bind("to", clamp(body.path("timeoutSec").asInt(300), 10, 3600))
                .bind("tags", toJsonArray(body.get("tags")))
                .bind("tasks", tasksJson)
                .bind("params", WorkspaceJson.write(normalizedParams))
                .bind("notifs", notifsJson)
                .bind("trig", WorkspaceJson.write(assetSpec.toMap()))
                .bind("maxConc", clamp(body.path("maxConcurrentRuns").asInt(1), 1, 20))
                .bind("qEn", body.path("queueEnabled").asBoolean(true))
                .bind("durTh", durThreshold)
                .bind("now", ts(now)).execute();
        return jobRow(JobAccess.requireJob(h, user, id, Action.EDIT));
    }

    public List<String> scheduledQueryIds(AuthenticatedUser user)
    {
        return jdbi.withHandle(h -> JobAccess.scheduledQueryIds(h, user));
    }

    public List<Map<String, Object>> querySchedules(AuthenticatedUser user, String queryId)
    {
        return jdbi.inTransaction(h -> {
            WorkspaceStore.lockScheduleSource(h, user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), queryId);
            return JobAccess.querySchedules(h, user, queryId, null).mapToMap().map(EngineeringStore::jobRow).list();
        });
    }

    public Map<String, Object> createQuerySchedule(AuthenticatedUser user, String queryId, JsonNode body)
    {
        QuerySchedule schedule = QuerySchedule.parse(body, true);
        return jdbi.inTransaction(h -> {
            var source = WorkspaceStore.lockScheduleSource(h, user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), queryId);
            schedule.requireCurrent(source.updatedAt());
            SavedQueryParameters.requireSchedulable(h.createQuery("SELECT sql_text FROM ws_query WHERE tenant=:tenant AND id=:id")
                    .bind("tenant", user.tenant()).bind("id", queryId).mapTo(String.class).one());
            return insertJob(h, user, schedule.jobDefinition(queryId, source.name()));
        });
    }

    public Map<String, Object> updateQuerySchedule(AuthenticatedUser user, String queryId, String jobId, JsonNode body)
    {
        QuerySchedule schedule = QuerySchedule.parse(body, false);
        return jdbi.inTransaction(h -> {
            JobAccess.lockJob(h, user, jobId, Action.EDIT);
            WorkspaceStore.lockScheduleSource(h, user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), queryId);
            var current = JobAccess.querySchedules(h, user, queryId, jobId).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("该查询的调度计划不存在或已移除"));
            if (Boolean.TRUE.equals(current.get("schedule_locked"))) {
                throw new WorkspaceApiException(409, "SCHEDULE_LOCKED", "作业已发布或正在审批，请在作业发布流程中管理调度");
            }
            schedule.requireCurrent(toInstant(current.get("updated_at")));
            // Removing a schedule retires the trigger only. Job history, tasks and ACL remain intact.
            h.createUpdate("""
                            UPDATE ws_job SET name=:name, schedule_cron=:cron, timezone=:tz, enabled=:enabled,
                                updated_at=GREATEST(clock_timestamp(), updated_at + INTERVAL '1 microsecond')
                            WHERE tenant=:tenant AND id=:job
                            """)
                    .bind("name", schedule.name()).bind("cron", schedule.cron()).bind("tz", schedule.timezone())
                    .bind("enabled", schedule.enabled()).bind("tenant", user.tenant()).bind("job", jobId).execute();
            return jobRow(JobAccess.requireJob(h, user, jobId, Action.EDIT));
        });
    }

    public Map<String, Object> updateJob(AuthenticatedUser user, String id, JsonNode body)
    {
        String tenant = user.tenant();
        return jdbi.inTransaction(h -> {
            // If a referenced query has been removed or unshared, let the original owner
            // replace the full definition without disclosing the old SQL or losing history.
            Map<String, Object> existing = JobAccess.lockJob(h, user, id, Action.VIEW);
            if (!Boolean.TRUE.equals(existing.get("edit_allowed"))
                    && !(Boolean.TRUE.equals(existing.get("creator")) && body.path("tasks").isArray() && !body.path("tasks").isEmpty())) {
                throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "无权修改作业或引用的查询已不可用");
            }
            if (body.has("expectedUpdatedAt") && !requireVersionTime(body.get("expectedUpdatedAt")).equals(toInstant(existing.get("updated_at")))) {
                throw new WorkspaceApiException(409, "JOB_CHANGED", "作业已更新，请刷新后再保存");
            }
            boolean publishedGit = existing.get("approved_approval_id") != null && h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_approval WHERE tenant=:t AND git_job_id=:j
                                AND id=:id AND status='EXECUTED')
                            """).bind("t", tenant).bind("j", id).bind("id", existing.get("approved_approval_id"))
                    .mapTo(Boolean.class).one();
            // The editor sends the entire definition even when only the description changed.
            String cron = body.has("scheduleCron") ? jobCron(body) : null;
            String timezone = body.has("timezone") ? body.path("timezone").asText("Asia/Shanghai") : null;
            Integer retries = body.has("maxRetries") ? clamp(body.path("maxRetries").asInt(0), 0, 5) : null;
            Integer timeout = body.has("timeoutSec") ? clamp(body.path("timeoutSec").asInt(300), 10, 3600) : null;
            String principal = publishedGit ? null : blankToNull(body.path("servicePrincipalId").asText(""));
            String tasks = body.has("tasks") ? jobTasks(body.get("tasks")) : null;
            // Keep the original JSON key order used by historical definition hashes.
            if (tasks != null && body.get("tasks").equals(parseJsonOr(existing.get("tasks_json"), null))) {
                tasks = null;
            }
            Integer maxConc = body.has("maxConcurrentRuns") ? clamp(body.path("maxConcurrentRuns").asInt(1), 1, 20) : null;
            Boolean queueEnabled = body.has("queueEnabled") ? body.path("queueEnabled").asBoolean(true) : null;
            boolean hasDurThreshold = body.has("durationThresholdSec");
            Integer durThreshold = (hasDurThreshold && !body.get("durationThresholdSec").isNull())
                    ? clamp(body.path("durationThresholdSec").asInt(0), 10, 86400) : null;
            Map<String, String> existingParams = JobParameters.fromMap(parseJsonOr(existing.get("parameters_json"), Map.of()));
            Map<String, String> nextParams = body.has("parameters") ? JobParameters.normalize(body.get("parameters")) : null;
            String paramsJson = (nextParams != null && !nextParams.equals(existingParams)) ? WorkspaceJson.write(nextParams) : null;
            JsonNode effectiveTasks = body.has("tasks") ? body.get("tasks") : WorkspaceJson.tryParse(str(existing.get("tasks_json")));
            JobParameters.validateTasks(effectiveTasks, nextParams != null ? nextParams : existingParams);
            String notifsJson = body.has("notifications") ? normalizedNotificationsJson(body.get("notifications")) : null;
            JobAssets.Spec existingAssets = JobAssets.fromObject(parseJsonOr(existing.get("trigger_config_json"), Map.of()));
            JobAssets.Spec nextAssets = body.has("triggerConfig") ? JobAssets.parse(body.get("triggerConfig")) : null;
            String effectiveCron = cron != null ? cron : str(existing.get("schedule_cron"));
            JobAssets.validateWithSchedule(nextAssets != null ? nextAssets : existingAssets, effectiveCron);
            String trigJson = (nextAssets != null && !nextAssets.toMap().equals(existingAssets.toMap()))
                    ? WorkspaceJson.write(nextAssets.toMap()) : null;
            int existingMaxConc = existing.get("max_concurrent_runs") instanceof Number n ? n.intValue() : 1;
            if ("AIRFLOW_EXTERNAL".equals(existing.get("job_source"))
                    && (tasks != null
                        || (cron != null && !cron.equals(existing.get("schedule_cron")))
                        || trigJson != null
                        || (principal != null && !principal.equals(existing.get("service_principal_id"))))) {
                throw WorkspaceApiException.badRequest("EXTERNAL_DAG_READ_ONLY_SPEC",
                        "外部 Airflow DAG 的调度表达式、任务定义与触发配置由 Airflow 侧维护，请通过「同步元数据」更新");
            }
            boolean invalidateApproval = !publishedGit && (tasks != null
                    || paramsJson != null
                    || trigJson != null
                    || (maxConc != null && maxConc != existingMaxConc)
                    || (cron != null && !cron.equals(existing.get("schedule_cron")))
                    || (timezone != null && !timezone.equals(existing.get("timezone")))
                    || (retries != null && !retries.equals(existing.get("max_retries")))
                    || (timeout != null && !timeout.equals(existing.get("timeout_sec")))
                    || (principal != null && !principal.equals(existing.get("service_principal_id"))));
            h.createUpdate("""
                            UPDATE ws_job SET
                              name = COALESCE(:name, name),
                              description = COALESCE(:desc, description),
                              schedule_cron = COALESCE(:cron, schedule_cron),
                              timezone = COALESCE(:tz, timezone),
                              enabled = COALESCE(:en, enabled),
                              favorite = COALESCE(:fav, favorite),
                              max_retries = COALESCE(:ret, max_retries),
                              timeout_sec = COALESCE(:to, timeout_sec),
                              tags_json = COALESCE(:tags, tags_json),
                              tasks_json = COALESCE(:tasks, tasks_json),
                              parameters_json = COALESCE(:params, parameters_json),
                              notifications_json = COALESCE(:notifs, notifications_json),
                              trigger_config_json = COALESCE(:trig, trigger_config_json),
                              max_concurrent_runs = COALESCE(:maxConc, max_concurrent_runs),
                              queue_enabled = COALESCE(:qEn, queue_enabled),
                              duration_threshold_sec = CASE WHEN :hasDurTh THEN :durTh ELSE duration_threshold_sec END,
                              service_principal_id = COALESCE(:spId, service_principal_id),
                              approved_approval_id = CASE WHEN :inv THEN NULL ELSE approved_approval_id END,
                              approved_payload_sha256 = CASE WHEN :inv THEN NULL ELSE approved_payload_sha256 END,
                              updated_at = GREATEST(clock_timestamp(), updated_at + INTERVAL '1 microsecond')
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "作业名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("cron", cron)
                    .bind("tz", timezone)
                    .bind("en", body.has("enabled") ? body.path("enabled").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("ret", retries)
                    .bind("to", timeout)
                    .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                    .bind("tasks", tasks)
                    .bind("params", paramsJson)
                    .bind("notifs", notifsJson)
                    .bind("trig", trigJson)
                    .bind("maxConc", maxConc)
                    .bind("qEn", queueEnabled)
                    .bind("hasDurTh", hasDurThreshold)
                    .bind("durTh", durThreshold)
                    .bind("spId", principal)
                    .bind("inv", invalidateApproval)
                    .bind("id", id).bind("t", tenant).execute();
            return jobRow(JobAccess.requireJob(h, user, id, Action.EDIT));
        });
    }

    public void deleteJob(AuthenticatedUser user, String id)
    {
        jdbi.useTransaction(h -> {
            JobAccess.lockJob(h, user, id, Action.MANAGE);
            JobAccess.requireNoGitSchedule(h, user.tenant(), id);
            // ws_job_run cascades on deletion. Check under the same parent lock used to reserve runs.
            if (h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_job_run WHERE tenant=:t AND job_id=:id
                                AND status IN ('QUEUED','RUNNING'))
                            """).bind("t", user.tenant()).bind("id", id).mapTo(Boolean.class).one()) {
                throw new WorkspaceApiException(409, "JOB_RUN_IN_PROGRESS", "作业有排队中或运行中的记录，请待其结束后再删除");
            }
            h.createUpdate("DELETE FROM ws_acl WHERE tenant=:t AND resource_kind='job' AND resource_id=:id")
                    .bind("t", user.tenant()).bind("id", id).execute();
            h.createUpdate("DELETE FROM ws_job WHERE tenant=:t AND id=:id")
                    .bind("t", user.tenant()).bind("id", id).execute();
        });
    }

    String insertJobRunStart(AuthenticatedUser user, String jobId, Map<String, Object> prepared, String triggerType,
            boolean released, String gitReleaseId)
    {
        return insertJobRunStart(user, jobId, prepared, triggerType, released, gitReleaseId, null);
    }

    String insertJobRunStart(AuthenticatedUser user, String jobId, Map<String, Object> prepared, String triggerType,
            boolean released, String gitReleaseId, LocalDate businessDate)
    {
        return insertJobRunStart(user, jobId, prepared, triggerType, released, gitReleaseId, businessDate, null);
    }

    String insertJobRunStart(AuthenticatedUser user, String jobId, Map<String, Object> prepared, String triggerType,
            boolean released, String gitReleaseId, LocalDate businessDate, EtlRelease hosted)
    {
        return insertJobRunStart(user, jobId, prepared, triggerType, released, gitReleaseId, businessDate, hosted, Map.of());
    }

    String insertJobRunStart(AuthenticatedUser user, String jobId, Map<String, Object> prepared, String triggerType,
            boolean released, String gitReleaseId, LocalDate businessDate, EtlRelease hosted, Map<String, String> runParameters)
    {
        String tenant = user.tenant();
        String runId = newId("run");
        jdbi.useTransaction(h -> {
            Map<String, Object> current = runRow(JobAccess.lockJob(h, user, jobId, released ? Action.DISPATCH : Action.RUN));
            for (String field : List.of("tasks", "name", "projectId", "maxRetries", "timeoutSec", "canViewLogs",
                    "scheduleCron", "timezone", "servicePrincipalId", "approvedApprovalId", "approvedPayloadSha256")) {
                if (!Objects.equals(current.get(field), prepared.get(field))) {
                    throw new WorkspaceApiException(409, "JOB_CHANGED", "作业或授权已变化，请刷新后重新运行");
                }
            }
            int maxConcurrent = current.get("maxConcurrentRuns") instanceof Number n ? clamp(n.intValue(), 1, 20) : 1;
            boolean queueAllowed = !Boolean.FALSE.equals(current.get("queueEnabled"));
            if (!queueAllowed) {
                long activeRuns = h.createQuery("""
                                SELECT COUNT(*) FROM ws_job_run
                                WHERE tenant = :t AND job_id = :job AND status IN ('QUEUED', 'RUNNING')
                                """).bind("t", tenant).bind("job", jobId).mapTo(Long.class).one();
                if (activeRuns >= maxConcurrent) {
                    throw new WorkspaceApiException(409, "JOB_CONCURRENCY_LIMIT",
                            "当前活跃运行数（" + activeRuns + "）已达最大并发上限（" + maxConcurrent + "），且未开启并发排队");
                }
            }
            String initial = "[]";
            if (businessDate != null || gitReleaseId != null) {
                RepairStore.requireAvailable(h, tenant, jobId, businessDate == null ? "" : businessDate.toString(), false);
            }
            boolean hasParams = runParameters != null && !runParameters.isEmpty();
            if (businessDate != null || hosted != null || hasParams) {
                Map<String, Object> task = new LinkedHashMap<>();
                task.put("taskName", current.get("name"));
                task.put("status", "RUNNING");
                if (businessDate != null) task.put("businessDate", businessDate.toString());
                if (hasParams) task.put("parameters", runParameters);
                if (hosted != null) {
                    // Persist the identity before POST so a process restart can only reconcile, never re-submit.
                    HostedLogBinding.bindManual(task, runId, hosted);
                    task.put("airflowState", "unknown");
                }
                initial = WorkspaceJson.write(List.of(task));
            }
            h.createUpdate("""
                            INSERT INTO ws_job_run (id, job_id, job_name, tenant, trigger_type, triggered_by, status,
                                started_at, task_results_json, git_release_id)
                            VALUES (:id, :jid, :jname, :t, :tr, :by, 'RUNNING', clock_timestamp(), :initial, :release)
                            """)
                    .bind("initial", initial).bind("release", gitReleaseId)
                    .bind("id", runId).bind("jid", jobId).bind("jname", current.get("name")).bind("t", tenant)
                    .bind("tr", triggerType).bind("by", user.account()).execute();
            refreshSummary(h, tenant, jobId, runId);
        });
        return runId;
    }

    void updateJobRunProgress(String tenant, String jobId, String runId, long durationMs, List<Map<String, Object>> taskResults)
    {
        updateActiveRun(tenant, jobId, runId, h -> h.createUpdate("""
                        UPDATE ws_job_run SET duration_ms = :dur, task_results_json = :tr
                        WHERE id = :id AND tenant = :t AND job_id = :job AND status = 'RUNNING'
                        """)
                .bind("job", jobId).bind("dur", Math.max(0L, durationMs)).bind("tr", WorkspaceJson.write(taskResults))
                .bind("id", runId).bind("t", tenant).execute());
    }

    void finishJobRun(String tenant, String jobId, String runId, String status, long durationMs,
            List<Map<String, Object>> taskResults, String errorMessage)
    {
        updateActiveRun(tenant, jobId, runId, h -> h.createUpdate("""
                        UPDATE ws_job_run SET status = :st, finished_at = clock_timestamp(), duration_ms = :dur,
                               task_results_json = :tr, error_message = :err
                        WHERE id = :id AND tenant = :t AND job_id = :job AND status = 'RUNNING'
                        """)
                .bind("job", jobId).bind("st", status).bind("dur", Math.max(0L, durationMs))
                .bind("tr", WorkspaceJson.write(taskResults)).bind("err", errorMessage)
                .bind("id", runId).bind("t", tenant).execute());
    }

    public void finishGitJobRun(String tenant, String jobId, String runId, String releaseId, String airflowState)
    {
        finishGitJobRunWithStats(tenant, jobId, runId, releaseId, airflowState);
    }

    public record FinishedRunStats(String status, long durationMs, String triggerType) {}

    public FinishedRunStats finishGitJobRunWithStats(String tenant, String jobId, String runId, String releaseId, String airflowState)
    {
        String status = switch (airflowState) {
            case "success" -> "SUCCEEDED";
            case "failed", "release_changed", "dispatch_rejected" -> "FAILED";
            default -> throw new IllegalArgumentException("Expected a terminal Airflow state");
        };
        return jdbi.inTransaction(h -> {
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:job FOR UPDATE")
                    .bind("t", tenant).bind("job", jobId).mapTo(String.class).findOne().isEmpty()) {
                return null;
            }
            int updated = h.createUpdate("""
                            UPDATE ws_job_run SET status=:status, finished_at=clock_timestamp(),
                                duration_ms=GREATEST(duration_ms,CAST(EXTRACT(EPOCH FROM (clock_timestamp()-started_at))*1000 AS BIGINT)),
                                task_results_json=COALESCE((
                                    SELECT CAST(jsonb_agg((task - 'error') || jsonb_build_object(
                                        'status',CAST(:status AS TEXT),'airflowState',CAST(:state AS TEXT)) ORDER BY ord) AS TEXT)
                                    FROM jsonb_array_elements(CAST(task_results_json AS jsonb)) WITH ORDINALITY AS tasks(task,ord)
                                ),'[]')
                            WHERE tenant=:t AND job_id=:job AND id=:id AND git_release_id=:release AND status='RUNNING'
                            """).bind("t", tenant).bind("job", jobId).bind("id", runId)
                    .bind("release", releaseId).bind("state", airflowState).bind("status", status).execute();
            if (updated != 1) {
                return null;
            }
            refreshSummary(h, tenant, jobId, runId);
            return h.createQuery("SELECT duration_ms, trigger_type FROM ws_job_run WHERE tenant=:t AND job_id=:job AND id=:id")
                    .bind("t", tenant).bind("job", jobId).bind("id", runId)
                    .map((rs, ctx) -> new FinishedRunStats(status, rs.getLong(1), rs.getString(2)))
                    .findOne().orElse(new FinishedRunStats(status, 0L, "MANUAL"));
        });
    }

    public record JobAlertTarget(String jobName, JsonNode notifications, Integer durationThresholdSec) {}

    public JobAlertTarget loadAlertTarget(String tenant, String jobId)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT name, notifications_json, duration_threshold_sec FROM ws_job
                        WHERE tenant = :t AND id = :job
                        """).bind("t", tenant).bind("job", jobId)
                .map((rs, ctx) -> new JobAlertTarget(
                        rs.getString(1),
                        WorkspaceJson.tryParse(rs.getString(2)),
                        rs.getObject(3) == null ? null : rs.getInt(3)))
                .findOne().orElse(null));
    }

    public boolean claimDurationWarning(String tenant, String jobId, String runId)
    {
        return jdbi.withHandle(h -> h.createUpdate("""
                        UPDATE ws_job_run SET duration_warning_sent = TRUE
                        WHERE tenant = :t AND job_id = :job AND id = :id AND duration_warning_sent = FALSE
                        """).bind("t", tenant).bind("job", jobId).bind("id", runId).execute() == 1);
    }

    public Map<String, Object> recordIngestionAirflowRun(AuthenticatedUser user, String id, String dagId, String runId, String status, String message)
    {
        Map<String, Object> response = requirePipeline(user, id, "VIEWER");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        UPDATE ws_ingestion_pipeline
                        SET status = :st, last_airflow_dag_id = :dag, last_airflow_run_id = :run, last_run_at = :now, updated_at = :now
                        WHERE id = :id AND tenant = :t
                        """)
                .bind("st", status).bind("dag", nonBlank(dagId, "")).bind("run", nonBlank(runId, ""))
                .bind("now", ts(now)).bind("id", id).bind("t", user.tenant()).execute());
        response.put("status", status);
        response.put("lastAirflowDagId", nonBlank(dagId, ""));
        response.put("lastAirflowRunId", nonBlank(runId, ""));
        response.put("lastRunAt", now);
        response.put("updatedAt", now);
        response.put("lastRows", 0L);
        response.put("lastMessage", message);
        return response;
    }

    private void updateActiveRun(String tenant, String jobId, String runId, ToIntFunction<Handle> update)
    {
        jdbi.useTransaction(h -> {
            // Starts and deletes also lock the parent first. Do not hold this lock during remote calls.
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:job FOR UPDATE")
                    .bind("t", tenant).bind("job", jobId).mapTo(String.class).findOne().isEmpty()) return;
            if (update.applyAsInt(h) == 1) refreshSummary(h, tenant, jobId, runId);
        });
    }

    /** Same ordering as the run list. A late result belongs in its history row only. */
    public static void refreshSummary(Handle h, String tenant, String jobId, String runId)
    {
        h.createUpdate("""
                        UPDATE ws_job j SET last_run_status=r.status, last_run_at=COALESCE(r.finished_at,r.started_at),
                            updated_at=clock_timestamp()
                        FROM (SELECT id, status, started_at, finished_at FROM ws_job_run
                              WHERE tenant=:t AND job_id=:job ORDER BY started_at DESC, id DESC LIMIT 1) r
                        WHERE j.tenant=:t AND j.id=:job AND r.id=:id
                        """).bind("t", tenant).bind("job", jobId).bind("id", runId).execute();
    }

    public List<Map<String, Object>> listJobRuns(AuthenticatedUser user, String jobId, int limit)
    {
        return jdbi.withHandle(h -> {
            boolean byJob = jobId != null && !jobId.isBlank();
            if (byJob) {
                JobAccess.requireJob(h, user, jobId, Action.VIEW);
            }
            var q = JobAccess.runs(h, user, (byJob ? " AND j.id=:job" : "")
                    + " ORDER BY r.started_at DESC, r.id DESC LIMIT :lim").bind("lim", clamp(limit, 1, 200));
            if (byJob) q.bind("job", jobId);
            return q.mapToMap().map(EngineeringStore::jobRunRow).list();
        });
    }

    public Map<String, Object> getJobRun(AuthenticatedUser user, String runId)
    {
        return jobRunRow(visibleRun(user, runId));
    }

    private Map<String, Object> visibleRun(AuthenticatedUser user, String runId)
    {
        return jdbi.withHandle(h -> visibleRun(h, user, runId));
    }

    static Map<String, Object> visibleRun(Handle h, AuthenticatedUser user, String runId)
    {
        return JobAccess.runs(h, user, " AND r.id=:id").bind("id", runId)
                .mapToMap().findOne().orElseThrow(() -> WorkspaceApiException.notFound("运行记录不存在或不可见"));
    }

    record TimelineBinding(String dagId, String dagRunId, Instant origin, Set<String> taskKeys,
            Map<String, List<String>> dependencies, String jobId, String approvalId, String payloadSha256,
            String clientId, String businessDate, boolean repairEnabled, String bundle, String bundleVersion) {}

    /** Null means no verified per-task timeline. Inaccessible runs still raise the normal 404. */
    TimelineBinding timelineBinding(AuthenticatedUser user, String runId)
    {
        return jdbi.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> runBinding(h, user, runId, false));
    }

    TimelineBinding repairBinding(AuthenticatedUser user, String runId)
    {
        return jdbi.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> repairBinding(h, user, runId));
    }

    static TimelineBinding repairBinding(Handle h, AuthenticatedUser user, String runId)
    {
        var binding = runBinding(h, user, runId, true);
        if (binding == null) {
            throw new WorkspaceApiException(409, "JOB_REPAIR_UNAVAILABLE",
                    "仅支持当前发布版本中由 Airflow 确认失败的原始运行，请刷新后检查运行和发布状态");
        }
        return binding;
    }

    private static TimelineBinding runBinding(Handle h, AuthenticatedUser user, String runId, boolean repair)
    {
        var run = visibleRun(h, user, runId);
        if (repair && !canDispatch(run)) {
            throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "预览修复影响需具备作业运行权限");
        }
        String approval = str(run.get("git_release_id"));
        String job = str(run.get("job_id"));
        Instant origin = toInstant(run.get("started_at"));
        JsonNode results = taskResults(run);
        if (approval.isBlank() || origin == null || results.size() != 1 || "QUEUED".equals(run.get("status"))) return null;
        JsonNode task = results.get(0);
        String dagRun = task.path("airflowRunId").textValue();
        String state = task.path("airflowState").asText("");
        if (repair && ("REPAIR".equals(run.get("trigger_type")) || !"FAILED".equals(run.get("status")) || !"FAILED".equals(task.path("status").textValue())
                || !"failed".equals(state) || !task.has("payloadSha256"))) return null;
        if (!"AIRFLOW3".equals(task.path("scheduler").textValue())
                || !approval.equals(task.path("approvalId").textValue())
                || !str(run.get("id")).matches("[a-zA-Z0-9_-]{1,40}")
                || (!("uqp_" + run.get("id")).equals(dagRun)
                    && !(("SCHEDULED".equals(run.get("trigger_type")) || "ASSET".equals(run.get("trigger_type")))
                    && ScheduledRunRegistry.matches(user.tenant(), job, str(run.get("id")), dagRun)))
                || !Set.of("queued", "running", "success", "failed").contains(state)
                // Legacy pre-submission failures used "failed" without recording a scheduler receipt.
                || ("failed".equals(state) && task.has("error") && !task.has("bundleVersion"))) {
            return null;
        }
        // Historical executions retain their original graph after the draft or active release changes.
        var release = h.createQuery("""
                        SELECT payload_json, payload_sha256 FROM ws_approval
                        WHERE tenant=:tenant AND git_job_id=:job AND id=:approval
                          AND kind='ETL_RELEASE' AND status='EXECUTED'
                        """).bind("tenant", user.tenant()).bind("job", job).bind("approval", approval)
                .mapToMap().findOne().orElse(null);
        if (release == null) return null;
        String raw = str(release.get("payload_json"));
        String sha = str(release.get("payload_sha256"));
        if (!ApprovalStore.sha256Hex(raw).equals(sha)
                || (Set.of("BACKFILL", "REPAIR").contains(run.get("trigger_type")) && !task.has("payloadSha256"))
                || (task.has("payloadSha256") && !sha.equals(task.get("payloadSha256").textValue()))) return null;
        JsonNode snapshot = WorkspaceJson.tryParse(raw);
        // GitTarget.dagId is scoped to a tenant and job. Never route to an ID supplied by a task alone.
        String dag = EtlRelease.gitDagId(user.tenant(), job);
        if (snapshot == null || !EtlRelease.VERSION.equals(snapshot.path("version").textValue())
                || !user.tenant().equals(snapshot.path("tenant").textValue())
                || !job.equals(snapshot.path("jobId").textValue())
                || !snapshot.path("repositoryId").isTextual() || snapshot.path("repositoryId").textValue().isBlank()
                || !dag.equals(snapshot.path("dagId").textValue())
                || !dag.equals(task.path("airflowDagId").textValue())) return null;
        String bundle = snapshot.path("bundle").asText("");
        String version = task.path("bundleVersion").asText("");
        if (repair && (!snapshot.path("bundle").isTextual() || bundle.isBlank()
                || !task.path("bundleVersion").isTextual() || version.isBlank()
                || !currentRelease(h, user.tenant(), job, approval, sha, snapshot))) return null;
        try {
            JobGraph graph = JobGraph.parse(snapshot.get("tasks"));
            if (!graph.explicit()) return null;
            boolean enabled = GitReleaseService.REPAIR_PROTOCOL.equals(snapshot.path("repairProtocol").textValue());
            LocalDate date = JobBusinessDate.tryParse(task.path("businessDate").textValue());
            if (repair && enabled) {
                boolean dated = JobBusinessDate.offset(snapshot.get("tasks")) != null;
                if (dated ? date == null : task.has("businessDate")) return null;
            }
            // Keep the timeline in author order and visit upstream tasks first for impact analysis.
            var keys = new LinkedHashSet<String>();
            for (int i = 0; i < graph.order().size(); i++) keys.add(graph.key(i));
            var dependencies = new LinkedHashMap<String, List<String>>();
            for (int i : graph.order()) dependencies.put(graph.key(i), graph.parents(i));
            if ("REPAIR".equals(run.get("trigger_type"))) {
                // Airflow reports a successful control task even where no engine work was submitted.
                String rawScope = h.createQuery("""
                                SELECT CAST(effective_keys AS text) FROM ws_job_repair
                                WHERE repair_run_id=:id AND source_run_id=:source
                                """).bind("id", runId).bind("source", task.path("sourceRunId").asText(""))
                        .mapTo(String.class).findOne().orElse("");
                var scope = WorkspaceJson.tryParse(rawScope);
                if (scope == null || !scope.isArray() || scope.isEmpty() || !scope.equals(task.path("effectiveKeys"))) return null;
                var executed = scope.valueStream().map(JsonNode::textValue).toList();
                keys.retainAll(executed);
                if (keys.size() != executed.size()) return null;
            }
            return new TimelineBinding(dag, dagRun, origin, Collections.unmodifiableSet(keys),
                    Collections.unmodifiableMap(dependencies), job, approval, sha,
                    snapshot.path("servicePrincipalClientId").asText(""), date == null ? "" : date.toString(), enabled, bundle, version);
        }
        catch (WorkspaceApiException malformed) {
            return null;
        }
    }

    // The current draft can diverge from the published DAG. Check only the production binding.
    private static boolean currentRelease(Handle h, String tenant, String job, String approval, String sha, JsonNode snapshot)
    {
        return h.createQuery("""
                        SELECT EXISTS (
                            SELECT 1 FROM ws_job j JOIN ws_principal p ON p.tenant=j.tenant AND p.id=j.service_principal_id
                            WHERE j.tenant=:tenant AND j.id=:job AND j.approved_approval_id=:approval
                              AND j.approved_payload_sha256=:sha AND COALESCE(j.project_id,'')=:project
                              AND p.kind='SERVICE_PRINCIPAL' AND p.status='ACTIVE'
                              AND p.id=:principal AND p.oauth_client_id=:client
                        )
                        """).bind("tenant", tenant).bind("job", job).bind("approval", approval).bind("sha", sha)
                .bind("project", snapshot.path("projectId").asText(""))
                .bind("principal", snapshot.path("servicePrincipalId").asText(""))
                .bind("client", snapshot.path("servicePrincipalClientId").asText(""))
                .mapTo(Boolean.class).one();
    }

    record LogTasks(JsonNode tasks, HostedLogBinding binding) {}

    LogTasks logTasks(AuthenticatedUser user, String runId, String hostedDag)
    {
        return jdbi.withHandle(h -> {
            var row = visibleRun(h, user, runId);
            if (!Boolean.TRUE.equals(row.get("log_allowed"))) {
                throw WorkspaceApiException.forbidden("JOB_LOG_FORBIDDEN", "未获授权查看此作业的日志");
            }
            JsonNode tasks = taskResults(row);
            if (hostedDag != null && row.get("git_release_id") == null) {
                if (tasks.isEmpty() || !tasks.get(0).path("hosted").booleanValue()) throw HostedLogBinding.invalid();
                return new LogTasks(tasks, HostedLogBinding.from(h, row, tasks.get(0), hostedDag));
            }
            if (tasks.valueStream().anyMatch(t -> t.has("hosted"))) throw HostedLogBinding.invalid();
            return new LogTasks(tasks, null);
        });
    }

    private static JsonNode taskResults(Map<String, Object> row)
    {
        JsonNode tasks = WorkspaceJson.tryParse(str(row.get("task_results_json")));
        return tasks != null && tasks.isArray() ? tasks : WorkspaceJson.MAPPER.createArrayNode();
    }

    /* ==================== Visual Data Prep ==================== */

    public List<Map<String, Object>> listPrepFlows(AuthenticatedUser user)
    {
        return acl.visible(user, "prep_flow", listPrepFlows(user.tenant()));
    }

    public List<Map<String, Object>> listPrepFlows(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_prep_flow WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", tenant).mapToMap().list().stream().map(EngineeringStore::prepFlowRow).toList());
    }

    public Map<String, Object> requirePrepFlow(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> flow = getPrepFlow(user.tenant(), id);
        if ("VIEWER".equals(permission)) return visiblePrepFlow(user, flow);
        acl.requireAccess(user, "prep_flow", id, permission);
        return flow;
    }

    private Map<String, Object> visiblePrepFlow(AuthenticatedUser user, Map<String, Object> flow)
    {
        return acl.visible(user, "prep_flow", List.of(flow)).stream().findFirst()
                .orElseThrow(() -> WorkspaceApiException.notFound("数据准备流不存在或不可见"));
    }

    public Map<String, Object> getPrepFlow(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_prep_flow WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(EngineeringStore::prepFlowRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("数据准备流不存在或不属于当前租户")));
    }

    private static String savedPrepSql(JsonNode patch, Map<String, Object> previous)
    {
        var fields = List.of("sourceCid", "sourceEngine", "sourceCatalog", "sourceSchema", "sourceTable", "steps");
        // null leaves the previous preview alone for metadata-only patches. Empty clears it.
        if (!previous.isEmpty() && fields.stream().noneMatch(patch::has)) return null;
        var merged = WorkspaceJson.MAPPER.createObjectNode();
        for (String field : fields) {
            merged.set(field, patch.has(field) ? patch.get(field) : WorkspaceJson.MAPPER.valueToTree(previous.get(field)));
        }
        if (merged.hasNonNull("steps") && !merged.get("steps").isArray()) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "数据准备步骤必须是数组");
        }
        PrepSqlCompiler.validateQuality(merged.path("steps"));
        if (merged.path("sourceTable").asText("").isBlank() || merged.path("sourceCid").asText("").isBlank()
                || (!merged.path("sourceCatalog").asText("").isBlank() && merged.path("sourceSchema").asText("").isBlank())) {
            return "";
        }
        return PrepSqlCompiler.compile(merged, PrepSqlCompiler.Purpose.PREVIEW);
    }

    public Map<String, Object> createPrepFlow(AuthenticatedUser user, JsonNode body)
    {
        String tenant = user.tenant();
        String owner = user.account();
        String name = requireName(body.path("name").asText(""), "数据准备流名称");
        String compiledSql = savedPrepSql(body, Map.of());
        String id = newId("prep");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_prep_flow (id, tenant, name, description, owner, domain, certified, deprecated, favorite,
                                                  source_cid, source_engine, source_catalog, source_schema, source_table, steps_json, compiled_sql, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :dom, :cert, :dep, :fav, :cid, :eng, :cat, :sch, :tbl, :steps, :sql, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("dom", body.path("domain").asText(""))
                .bind("cert", body.path("certified").asBoolean(false))
                .bind("dep", body.path("deprecated").asBoolean(false))
                .bind("fav", body.path("favorite").asBoolean(false))
                .bind("cid", body.path("sourceCid").asText(""))
                .bind("eng", nonBlank(body.path("sourceEngine").asText(""), "TRINO").toUpperCase(Locale.ROOT))
                .bind("cat", body.path("sourceCatalog").asText(""))
                .bind("sch", body.path("sourceSchema").asText(""))
                .bind("tbl", body.path("sourceTable").asText(""))
                .bind("steps", toJsonArray(body.get("steps")))
                .bind("sql", nonNull(compiledSql)).bind("now", ts(now)).execute());
        return visiblePrepFlow(user, getPrepFlow(tenant, id));
    }

    public Map<String, Object> updatePrepFlow(AuthenticatedUser user, String id, JsonNode body)
    {
        acl.requireAccess(user, "prep_flow", id, "EDITOR");
        String tenant = user.tenant();
        return jdbi.inTransaction(h -> {
            // Merge a partial source/step edit against the locked definition. A concurrent
            // update cannot leave the persisted SQL describing a different source or pipeline.
            var current = h.createQuery("SELECT * FROM ws_prep_flow WHERE id=:id AND tenant=:t FOR UPDATE")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne().map(EngineeringStore::prepFlowRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("数据准备流不存在或不属于当前租户"));
            String compiledSql = savedPrepSql(body, current);
            var updated = h.createQuery("""
                            UPDATE ws_prep_flow SET
                              name = COALESCE(:name, name),
                              description = COALESCE(:desc, description),
                              domain = COALESCE(:dom, domain),
                              certified = COALESCE(:cert, certified),
                              deprecated = COALESCE(:dep, deprecated),
                              favorite = COALESCE(:fav, favorite),
                              source_cid = COALESCE(:cid, source_cid),
                              source_engine = COALESCE(:eng, source_engine),
                              source_catalog = COALESCE(:cat, source_catalog),
                              source_schema = COALESCE(:sch, source_schema),
                              source_table = COALESCE(:tbl, source_table),
                              steps_json = COALESCE(:steps, steps_json),
                              compiled_sql = COALESCE(:sql, compiled_sql),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            RETURNING *
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "数据准备流名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("dom", body.has("domain") ? body.path("domain").asText("") : null)
                    .bind("cert", body.has("certified") ? body.path("certified").asBoolean() : null)
                    .bind("dep", body.has("deprecated") ? body.path("deprecated").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("cid", body.has("sourceCid") ? body.path("sourceCid").asText("") : null)
                    .bind("eng", body.has("sourceEngine") ? nonBlank(body.path("sourceEngine").asText(""), "TRINO").toUpperCase(Locale.ROOT) : null)
                    .bind("cat", body.has("sourceCatalog") ? body.path("sourceCatalog").asText("") : null)
                    .bind("sch", body.has("sourceSchema") ? body.path("sourceSchema").asText("") : null)
                    .bind("tbl", body.has("sourceTable") ? body.path("sourceTable").asText("") : null)
                    .bind("steps", body.has("steps") ? toJsonArray(body.get("steps")) : null)
                    .bind("sql", compiledSql)
                    .bind("now", ts(Instant.now())).bind("id", id).bind("t", tenant)
                    .mapToMap().map(EngineeringStore::prepFlowRow).one();
            return visiblePrepFlow(user, updated);
        });
    }

    public void deletePrepFlow(AuthenticatedUser user, String id)
    {
        requirePrepFlow(user, id, "OWNER");
        deletePrepFlow(user.tenant(), id);
    }

    public void deletePrepFlow(String tenant, String id)
    {
        jdbi.useTransaction(h -> {
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'prep_flow' AND resource_id = :id")
                    .bind("t", tenant).bind("id", id).execute();
            int n = h.createUpdate("DELETE FROM ws_prep_flow WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("数据准备流不存在或不属于当前租户");
            }
        });
    }

    /* ==================== Data Ingestion ==================== */

    public List<Map<String, Object>> listIngestionPipelines(AuthenticatedUser user)
    {
        return acl.visible(user, "ingestion", jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_ingestion_pipeline WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", user.tenant()).mapToMap().map(row -> ingestionRow(row, user.account())).list()));
    }

    public Map<String, Object> requirePipeline(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> pipeline = getIngestionPipeline(user.tenant(), user.account(), id);
        acl.requireAccess(user, "ingestion", id, permission);
        return pipeline;
    }

    private Map<String, Object> getIngestionPipeline(String tenant, String account, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_ingestion_pipeline WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(row -> ingestionRow(row, account))
                .orElseThrow(() -> WorkspaceApiException.notFound("数据接入管道不存在或不属于当前租户")));
    }

    public Map<String, Object> createIngestionPipeline(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "接入管道名称");
        String id = newId("ing");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_ingestion_pipeline (id, tenant, name, description, owner, connector_type, source_config_json,
                                                           target_cid, target_engine, target_catalog, target_schema, target_table, schedule_cron, status, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :conn, :scfg, :tcid, :teng, :tcat, :tsch, :ttbl, :cron, 'READY', :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("conn", nonBlank(body.path("connectorType").asText(""), "MYSQL_SYNC").toUpperCase())
                .bind("scfg", toJsonObject(body.get("sourceConfig")))
                .bind("tcid", body.path("targetCid").asText(""))
                .bind("teng", nonBlank(body.path("targetEngine").asText(""), "TRINO").toUpperCase())
                .bind("tcat", body.path("targetCatalog").asText(""))
                .bind("tsch", body.path("targetSchema").asText(""))
                .bind("ttbl", body.path("targetTable").asText(""))
                .bind("cron", body.path("scheduleCron").asText(""))
                .bind("now", ts(now)).execute());
        return getIngestionPipeline(tenant, owner, id);
    }

    public Map<String, Object> updateIngestionProbeResult(AuthenticatedUser user, String id, String status, long rows, String message)
    {
        Map<String, Object> response = requirePipeline(user, id, "VIEWER");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        UPDATE ws_ingestion_pipeline SET status = :st, last_run_at = :now, updated_at = :now
                        WHERE id = :id AND tenant = :t
                        """)
                .bind("st", status).bind("now", ts(now)).bind("id", id).bind("t", user.tenant()).execute());
        response.put("status", status);
        response.put("lastRunAt", now);
        response.put("updatedAt", now);
        response.put("lastRows", rows);
        response.put("lastMessage", message);
        return response;
    }

    public void markJobApproved(AuthenticatedUser user, String jobId, String approvalId, String payloadSha256,
            String servicePrincipalId, String expectedDefinition)
    {
        String tenant = user.tenant();
        jdbi.useTransaction(h -> {
            Map<String, Object> current = requirePublishable(jobRow(JobAccess.lockJob(h, user, jobId, Action.EDIT)));
            JobAccess.requireNoGitSchedule(h, tenant, jobId);
            if (!EtlRelease.definitionHash(current).equals(expectedDefinition)) {
                throw new WorkspaceApiException(409, "JOB_CHANGED", "生效前作业定义已变化，请重新提审");
            }
            int n = h.createUpdate("""
                            UPDATE ws_job SET
                              service_principal_id = :spId,
                              approved_approval_id = :aprId,
                              approved_payload_sha256 = :sha,
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("spId", servicePrincipalId)
                    .bind("aprId", approvalId)
                    .bind("sha", payloadSha256)
                    .bind("now", ts(Instant.now()))
                    .bind("id", jobId)
                    .bind("t", tenant)
                    .execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("作业不存在或不属于当前租户");
            }
        });
    }

    public Map<String, Object> markPipelineApproved(String tenant, String pipelineId, String approvalId, String payloadSha256, String servicePrincipalId)
    {
        jdbi.useHandle(h -> {
            int n = h.createUpdate("""
                            UPDATE ws_ingestion_pipeline SET
                              service_principal_id = :spId,
                              approved_approval_id = :aprId,
                              approved_payload_sha256 = :sha,
                              status = 'APPROVED',
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("spId", servicePrincipalId)
                    .bind("aprId", approvalId)
                    .bind("sha", payloadSha256)
                    .bind("now", ts(Instant.now()))
                    .bind("id", pipelineId)
                    .bind("t", tenant)
                    .execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("数据接入管道不存在或不属于当前租户");
            }
        });
        return getIngestionPipeline(tenant, "", pipelineId);
    }

    public void deleteIngestionPipeline(AuthenticatedUser user, String id)
    {
        requirePipeline(user, id, "OWNER");
        deleteById(jdbi, "ws_ingestion_pipeline", user.tenant(), id, "数据接入管道不存在或不属于当前租户");
    }

    /* ==================== Row Mappers ==================== */

    private static boolean canDispatch(Map<String, Object> row)
    {
        return Boolean.TRUE.equals(row.get("run_allowed")) || Boolean.TRUE.equals(row.get("release_run_allowed"));
    }

    private static Map<String, Object> jobRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("scheduleCron", r.get("schedule_cron"));
        m.put("timezone", r.get("timezone"));
        m.put("enabled", Boolean.TRUE.equals(r.get("enabled")));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite")));
        m.put("maxRetries", r.get("max_retries"));
        m.put("timeoutSec", r.get("timeout_sec"));
        m.put("maxConcurrentRuns", r.get("max_concurrent_runs") instanceof Number n ? n.intValue() : 1);
        m.put("queueEnabled", !Boolean.FALSE.equals(r.get("queue_enabled")));
        if (r.get("duration_threshold_sec") instanceof Number n) {
            m.put("durationThresholdSec", n.intValue());
        }
        m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        m.put("parameters", parseJsonOr(r.get("parameters_json"), Map.of()));
        m.put("notifications", parseJsonOr(r.get("notifications_json"), Map.of()));
        m.put("triggerConfig", parseJsonOr(r.get("trigger_config_json"), Map.of()));
        m.put("projectId", r.get("project_id"));
        m.put("canEdit", r.get("edit_allowed"));
        m.put("canRun", canDispatch(r));
        m.put("canViewLogs", r.get("log_allowed"));
        m.put("canDelete", r.get("manage_allowed"));
        m.put("canManageAcl", r.get("manage_allowed"));
        m.put("canBindProject", r.get("creator"));
        Object tasks = parseJsonOr(r.get("tasks_json"), List.of());
        if (tasks instanceof JsonNode nodes && nodes.isArray() && !nodes.isEmpty()) {
            Integer offset = JobBusinessDate.readOffset(nodes.get(0));
            if (offset != null) m.put("businessDateOffsetDays", offset);
        }
        m.put("tasks", Boolean.TRUE.equals(r.get("edit_allowed")) ? tasks : List.of());
        if (parseJsonOr(r.get("run_calendar"), null) instanceof JsonNode calendar && calendar.path("timezone").isTextual()) {
            m.put("runTimezone", calendar.get("timezone").textValue());
            Integer offset = JobBusinessDate.readOffset(calendar);
            if (offset != null) m.put("runBusinessDateOffsetDays", offset);
        }
        m.put("servicePrincipalId", r.get("service_principal_id"));
        m.put("approvedApprovalId", r.get("approved_approval_id"));
        if (r.containsKey("schedule_locked")) {
            m.put("scheduleLocked", r.get("schedule_locked"));
        }
        m.put("approvedPayloadSha256", r.get("approved_payload_sha256"));
        m.put("jobSource", nonBlank(str(r.get("job_source")), "WORKSPACE"));
        String extDagId = str(r.get("external_dag_id"));
        if (!extDagId.isBlank()) {
            m.put("externalDagId", extDagId);
            m.put("externalDagMeta", parseJsonOr(r.get("external_dag_meta_json"), Map.of()));
        }
        m.put("lastRunStatus", r.get("last_run_status"));
        m.put("lastRunAt", toInstant(r.get("last_run_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> jobRunRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("jobId", r.get("job_id"));
        m.put("jobName", r.get("job_name"));
        m.put("tenantId", r.get("tenant"));
        m.put("triggerType", r.get("trigger_type"));
        m.put("triggeredBy", r.get("triggered_by"));
        m.put("status", r.get("status"));
        m.put("startedAt", toInstant(r.get("started_at")));
        m.put("finishedAt", toInstant(r.get("finished_at")));
        m.put("durationMs", r.get("duration_ms"));
        // Published Git runs use the approved snapshot, not the reader's access to current draft queries.
        m.put("canRun", str(r.get("git_release_id")).isBlank() ? r.get("run_allowed") : canDispatch(r));
        m.put("canViewLogs", r.get("log_allowed"));
        // Historical JSON can contain raw Airflow output, URLs, SQL, table names and exceptions.
        // Even a LOG grant must use the separate, re-authorized and redacted endpoint.
        var summary = WorkspaceJson.MAPPER.createArrayNode();
        boolean airflow = false;
        var results = taskResults(r);
        if ("REPAIR".equals(r.get("trigger_type")) && results.size() == 1) {
            RepairStore.project(m, results.get(0));
        }
        for (JsonNode task : results) {
            var node = summary.addObject();
            String key = task.path("taskKey").textValue();
            if (JobGraph.validKey(key)) node.put("taskKey", key);
            JsonNode offset = task.path("offsetMs");
            if ("DIRECT".equals(task.path("scheduler").textValue()) && offset.isIntegralNumber() && offset.canConvertToLong()
                    && offset.longValue() >= 0 && offset.longValue() <= 9_007_199_254_740_991L) {
                node.put("offsetMs", offset.longValue());
            }
            var date = JobBusinessDate.tryParse(task.path("businessDate").textValue());
            if (date != null) node.put("businessDate", date.toString());
            for (String field : List.of("taskName", "engine", "scheduler", "channel", "status",
                    "attempts", "durationMs", "rowCount", "airflowState")) {
                if (task.path(field).isTextual() || task.path(field).isNumber()) node.set(field, task.get(field));
            }
            if ("AIRFLOW3".equals(task.path("scheduler").asText()) && "failed".equals(task.path("airflowState").asText())
                    && task.has("error") && !task.has("bundleVersion")) {
                node.put("airflowState", "unverified");
            }
            airflow |= !task.path("airflowRunId").asText("").isBlank() || !task.path("airflowLog").asText("").isBlank();
        }
        m.put("taskResults", summary);
        m.put("hasAirflowLogs", airflow && Boolean.TRUE.equals(r.get("log_allowed")));
        m.put("errorMessage", "FAILED".equals(r.get("status")) ? "作业执行失败，请联系作业负责人或查看授权日志" : null);
        return m;
    }

    private static Map<String, Object> prepFlowRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("domain", r.get("domain"));
        m.put("certified", Boolean.TRUE.equals(r.get("certified")));
        m.put("deprecated", Boolean.TRUE.equals(r.get("deprecated")));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite")));
        m.put("sourceCid", r.get("source_cid"));
        m.put("sourceEngine", r.get("source_engine"));
        m.put("sourceCatalog", r.get("source_catalog"));
        m.put("sourceSchema", r.get("source_schema"));
        m.put("sourceTable", r.get("source_table"));
        m.put("steps", parseJsonOr(r.get("steps_json"), List.of()));
        m.put("compiledSql", r.get("compiled_sql"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> ingestionRow(Map<String, Object> r, String account)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("connectorType", r.get("connector_type"));
        m.put("sourceConfig", account.equals(r.get("owner")) ? parseJsonOr(r.get("source_config_json"), Map.of()) : Map.of());
        m.put("targetCid", r.get("target_cid"));
        m.put("targetEngine", r.get("target_engine"));
        m.put("targetCatalog", r.get("target_catalog"));
        m.put("targetSchema", r.get("target_schema"));
        m.put("targetTable", r.get("target_table"));
        m.put("scheduleCron", r.get("schedule_cron"));
        m.put("servicePrincipalId", r.get("service_principal_id"));
        m.put("approvedApprovalId", r.get("approved_approval_id"));
        m.put("approvedPayloadSha256", r.get("approved_payload_sha256"));
        m.put("status", r.get("status"));
        m.put("lastAirflowDagId", str(r.get("last_airflow_dag_id")));
        m.put("lastAirflowRunId", str(r.get("last_airflow_run_id")));
        m.put("lastRunAt", toInstant(r.get("last_run_at")));
        m.put("lastRows", null);
        m.put("lastMessage", null);
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
