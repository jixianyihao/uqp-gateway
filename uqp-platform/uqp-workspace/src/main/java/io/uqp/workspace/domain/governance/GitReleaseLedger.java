package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.Airflow3Client;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobNotificationDispatcher;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.newId;
import static io.uqp.workspace.support.StoreSupport.str;
import static io.uqp.workspace.support.StoreSupport.toInstant;

/** One open request per job. Leases cover remote calls without holding a JDBC connection. */
final class GitReleaseLedger
{
    private static final Logger log = LoggerFactory.getLogger(GitReleaseLedger.class);

    record Item(String tenant, String id, String job, String requester, String sha, JsonNode payload,
            Map<String, Object> result, String lease) {}

    private final Jdbi db;
    private String afterRunId = "";

    GitReleaseLedger(Jdbi db)
    {
        this.db = db;
    }

    Map<String, String> selected(String tenant, String job)
    {
        return db.withHandle(h -> h.createQuery("""
                        SELECT payload_json FROM ws_approval
                        WHERE tenant=:t AND git_job_id=:j AND status IN ('GIT_PENDING','EXECUTED')
                        ORDER BY created_at DESC LIMIT 1
                        """).bind("t", tenant).bind("j", job).mapTo(String.class).findOne()
                .map(WorkspaceJson::tryParse)
                .map(p -> Map.of("repositoryId", p.path("repositoryId").asText(), "directory", p.path("directory").asText()))
                .orElse(Map.of()));
    }

    void create(AuthenticatedUser user, String principalId, String id, String title, String reason,
            Map<String, Object> payload, String digest, Map<String, Object> checkedJob)
    {
        String job = str(payload.get("jobId"));
        db.useTransaction(h -> {
            Map<String, Object> row = EngineeringStore.lockReleaseCandidate(h, user, checkedJob);
            if (!Boolean.TRUE.equals(row.get("run_allowed"))) {
                throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "发布作业需要编辑及运行权限");
            }
            String cron = str(payload.get("scheduleCron"));
            JobAssets.Spec payloadAssets = JobAssets.fromObject(payload.get("triggerConfig"));
            GitReleaseService.requireEnabledSchedule(cron, Boolean.TRUE.equals(row.get("enabled")), payloadAssets.hasAssetTrigger());
            if (!cron.equals(str(row.get("schedule_cron"))) || !str(payload.get("timezone")).equals(str(row.get("timezone")))
                    || !payloadAssets.toMap().equals(JobAssets.parse(WorkspaceJson.tryParse(str(row.get("trigger_config_json")))).toMap())) {
                throw new WorkspaceApiException(409, "JOB_CHANGED", "作业调度或表资产触发已变化，请刷新后重新提交");
            }
            if (!str(row.get("project_id")).equals(str(payload.get("projectId")))) {
                throw new WorkspaceApiException(409, "JOB_CHANGED", "作业归属已变化，请刷新后重新提交");
            }
            String last = h.createQuery("""
                            SELECT payload_json FROM ws_approval
                            WHERE tenant=:t AND git_job_id=:j AND status='EXECUTED'
                            ORDER BY created_at DESC LIMIT 1
                            """).bind("t", user.tenant()).bind("j", job).mapTo(String.class).findOne().orElse(null);
            if (last != null) {
                JsonNode prior = WorkspaceJson.tryParse(last);
                for (String key : List.of("repositoryId", "project", "branch", "path", "bundle", "dagId")) {
                    if (!prior.path(key).asText().equals(str(payload.get(key)))) {
                        throw new WorkspaceApiException(409, "GIT_TARGET_LOCKED", "已有计划绑定该仓库和目录，请先办理调度迁移");
                    }
                }
            }
            int n = h.createUpdate("""
                            INSERT INTO ws_approval (id,tenant,kind,title,reason,risk_level,status,requester_principal_id,
                              requester_account,target_summary,payload_json,payload_sha256,result_json,git_job_id)
                            VALUES (:id,:t,'ETL_RELEASE',:title,:reason,'HIGH','GIT_PENDING',:pid,:acct,:summary,:payload,:sha,:result,:j)
                            ON CONFLICT DO NOTHING
                            """)
                    .bind("id", id).bind("t", user.tenant()).bind("title", title).bind("reason", reason)
                    .bind("pid", principalId).bind("acct", user.account()).bind("j", job)
                    .bind("summary", payload.get("project") + " / " + payload.get("path"))
                    .bind("payload", ApprovalStore.canonicalJson(payload)).bind("sha", digest)
                    .bind("result", WorkspaceJson.write(Map.of("phase", "SUBMITTING", "dagId", payload.get("dagId"), "path", payload.get("path"))))
                    .execute();
            if (n != 1) throw new WorkspaceApiException(409, "GIT_REVIEW_OPEN", "该作业已有待处理的 Git 发布单，请同步原单");
        });
    }

    List<Map<String, Object>> pending()
    {
        return db.withHandle(h -> h.createQuery("""
                        SELECT id,tenant FROM ws_approval WHERE status='GIT_PENDING' AND git_job_id IS NOT NULL
                        AND (sync_until IS NULL OR sync_until < NOW())
                        AND CAST(result_json AS jsonb)->>'phase' IN ('REVIEWING','WAITING_AIRFLOW')
                        ORDER BY updated_at LIMIT 40
                        """).mapToMap().list());
    }

    /** Save the version verified for this submission. The bundle may advance without changing the approved DAG. */
    void pinRun(EtlRelease release, String runId, String version)
    {
        var receipt = Map.of("scheduler", "AIRFLOW3", "approvalId", release.approvalId(),
                "payloadSha256", release.payloadSha256(), "airflowDagId", release.dagId(),
                "airflowRunId", "uqp_" + runId, "status", "RUNNING", "airflowState", "unknown", "bundleVersion", version);
        // Manual runs may start with an empty task list. Preserve business dates and repair lineage.
        int updated = db.withHandle(h -> h.createUpdate("""
                        UPDATE ws_job_run r
                        SET task_results_json=CAST(jsonb_build_array(
                            jsonb_build_object('taskName', r.job_name) ||
                            COALESCE(CAST(r.task_results_json AS jsonb)->0, CAST('{}' AS jsonb)) ||
                            CAST(:receipt AS jsonb)) AS text)
                        FROM ws_approval a
                        WHERE r.id=:run AND r.status='RUNNING' AND r.git_release_id=:approval
                          AND a.tenant=r.tenant AND a.git_job_id=r.job_id AND a.id=r.git_release_id
                          AND a.kind='ETL_RELEASE' AND a.status='EXECUTED' AND a.payload_sha256=:sha
                          AND jsonb_array_length(CAST(r.task_results_json AS jsonb)) <= 1
                          AND CAST(r.task_results_json AS jsonb)->0->'bundleVersion' IS NULL
                        """).bind("run", runId).bind("approval", release.approvalId()).bind("sha", release.payloadSha256())
                .bind("receipt", WorkspaceJson.write(receipt)).execute());
        if (updated != 1) {
            throw new WorkspaceApiException(409, "AIRFLOW_RUN_CONFLICT", "无法锁定本次运行的 Airflow 版本，请核对已有运行");
        }
    }

    void refreshRuns(Airflow3Client airflow, EngineeringStore jobs)
    {
        refreshRuns(airflow, jobs, null);
    }

    void refreshRuns(Airflow3Client airflow, EngineeringStore jobs, JobNotificationDispatcher notifier)
    {
        record ActiveRun(String tenant, String job, String id, String release, String payload, String sha,
                String tasks, boolean scheduled, String triggerType, Instant startedAt) {}

        // The single refresh worker advances past slow or unreachable runs, then wraps at the end.
        int batchSize = 40;
        List<ActiveRun> runs = db.withHandle(h -> h.createQuery("""
                        SELECT r.tenant,r.job_id,r.id,r.git_release_id,a.payload_json,a.payload_sha256,
                               r.task_results_json, r.trigger_type IN ('SCHEDULED','ASSET'), r.trigger_type, r.started_at
                        FROM ws_job_run r
                        JOIN ws_job j ON j.tenant=r.tenant AND j.id=r.job_id
                        JOIN ws_approval a ON a.tenant=r.tenant AND a.id=r.git_release_id AND a.git_job_id=r.job_id
                        WHERE r.git_release_id IS NOT NULL AND r.status='RUNNING'
                          AND r.started_at < NOW() - INTERVAL '10 seconds'
                          AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                          AND r.id > :after
                        ORDER BY r.id LIMIT :limit
                        """).bind("after", afterRunId).bind("limit", batchSize)
                .map((rs, ctx) -> new ActiveRun(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8),
                        rs.getString(9), toInstant(rs.getObject(10)))).list());
        afterRunId = runs.size() == batchSize ? runs.getLast().id() : "";
        for (ActiveRun run : runs) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                JsonNode snapshot = WorkspaceJson.tryParse(run.payload());
                if (snapshot == null || !run.tenant().equals(snapshot.path("tenant").textValue())
                        || !run.job().equals(snapshot.path("jobId").textValue())
                        || !ApprovalStore.sha256Hex(run.payload()).equals(run.sha())) {
                    log.warn("Ignoring invalid Git release snapshot for run {}", run.id());
                    continue;
                }
                // The job may already have a newer release. Only read the originally submitted run.
                String dagId = snapshot.path("dagId").textValue();
                JsonNode tasks = WorkspaceJson.tryParse(run.tasks());
                if (tasks == null || !tasks.isArray() || tasks.size() != 1) continue;
                JsonNode task = tasks.get(0);
                String source = task.path("airflowRunId").textValue();
                String bundle = snapshot.path("bundle").textValue();
                String version = task.path("bundleVersion").textValue();
                if (!EtlRelease.gitDagId(run.tenant(), run.job()).equals(dagId)
                        || !dagId.equals(task.path("airflowDagId").textValue())
                        || !run.release().equals(task.path("approvalId").textValue())
                        || !run.sha().equals(task.path("payloadSha256").textValue())
                        || !"AIRFLOW3".equals(task.path("scheduler").textValue())) continue;
                String state;
                // Legacy manual submissions could label themselves SCHEDULED. Only the new identity
                // format is registered externally. Never take an arbitrary run ID from a summary.
                if (run.scheduled() && run.id().length() == 40) {
                    if (!ScheduledRunRegistry.matches(run.tenant(), run.job(), run.id(), source)) continue;
                    state = airflow.getScheduledRun(dagId, bundle, version, source).state();
                }
                else {
                    if (!("uqp_" + run.id()).equals(source)) continue;
                    state = airflow.getDagRun(dagId, source, bundle, version).state();
                }
                if (!state.equals("success") && !state.equals("failed")) {
                    if (notifier != null && run.startedAt() != null) {
                        long elapsed = Math.max(0L, Duration.between(run.startedAt(), Instant.now()).toMillis());
                        notifier.checkRunningDurationWarning(run.tenant(), run.job(), run.id(), run.triggerType(), "AIRFLOW3", elapsed);
                    }
                    continue;
                }
                var finished = jobs.finishGitJobRunWithStats(run.tenant(), run.job(), run.id(), run.release(), state);
                if (finished != null && notifier != null) {
                    notifier.onRunTerminal(run.tenant(), run.job(), run.id(), finished.status(),
                            finished.triggerType(), "AIRFLOW3", finished.durationMs());
                }
            }
            catch (RuntimeException error) {
                log.warn("Airflow run refresh failed for {} ({})", run.id(), error.getClass().getSimpleName());
            }
        }
    }

    Item claim(String tenant, String id)
    {
        String lease = newId("sync");
        return db.withHandle(h -> h.createQuery("""
                        UPDATE ws_approval SET sync_lease=:lease, sync_until=NOW()+INTERVAL '3 minutes',updated_at=NOW()
                        WHERE id=:id AND tenant=:tenant AND git_job_id IS NOT NULL AND status='GIT_PENDING'
                          AND (sync_until IS NULL OR sync_until < NOW())
                        RETURNING git_job_id,requester_account,payload_json,payload_sha256,result_json
                        """).bind("lease", lease).bind("id", id).bind("tenant", tenant)
                .map((rs, ctx) -> new Item(tenant, id, rs.getString(1), rs.getString(2), rs.getString(4),
                        WorkspaceJson.tryParse(rs.getString(3)), WorkspaceJson.MAPPER.convertValue(
                                WorkspaceJson.tryParse(rs.getString(5)), new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {}), lease))
                .findOne().orElse(null));
    }

    void finish(Item item, String phase)
    {
        boolean published = phase.equals("PUBLISHED");
        String status = published ? "EXECUTED" : phase.equals("CLOSED") ? "REJECTED" : "GIT_PENDING";
        item.result.put("phase", phase);
        db.useTransaction(h -> {
            if (published) {
                int bound = h.createUpdate("""
                                UPDATE ws_job SET approved_approval_id=:id, approved_payload_sha256=:sha,
                                    service_principal_id=:sp,updated_at=NOW()
                                WHERE tenant=:t AND id=:job AND COALESCE(project_id, '')=:project
                                """).bind("id", item.id).bind("sha", item.sha)
                        .bind("sp", item.payload.path("servicePrincipalId").asText())
                        .bind("project", item.payload.path("projectId").asText(""))
                        .bind("t", item.tenant).bind("job", item.job).execute();
                if (bound != 1) throw new WorkspaceApiException(409, "JOB_CHANGED", "发布期间作业归属已变化，需核对调度状态");
            }
            int n = h.createUpdate("""
                            UPDATE ws_approval SET result_json=:result,status=:status,sync_lease=NULL,sync_until=NULL,
                                approver_account=:reviewer,updated_at=NOW(),
                                decided_at=CASE WHEN :terminal THEN NOW() ELSE decided_at END,
                                executed_at=CASE WHEN :published THEN NOW() ELSE executed_at END
                            WHERE tenant=:t AND id=:id AND status='GIT_PENDING' AND sync_lease=:lease
                            """).bind("status", status).bind("result", WorkspaceJson.write(item.result))
                    .bind("reviewer", str(item.result.get("reviewer"))).bind("terminal", !status.equals("GIT_PENDING"))
                    .bind("published", published).bind("t", item.tenant).bind("id", item.id).bind("lease", item.lease).execute();
            if (n != 1) throw new WorkspaceApiException(409, "RELEASE_SYNC_LOST", "发布单状态已更新，请刷新后确认");
        });
    }
}
