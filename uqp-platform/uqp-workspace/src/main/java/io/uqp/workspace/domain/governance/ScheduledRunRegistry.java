package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.Airflow3Client;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobBusinessDate;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.str;

/** Register a timetable or Asset-triggered run only when called by the trusted runner for a known Git release. */
public final class ScheduledRunRegistry
{
    private static final Pattern SCHEDULED = Pattern.compile("(?:scheduled|asset_triggered)__[A-Za-z0-9_.~:+-]{1,239}");
    private final Jdbi db;
    private final Airflow3Client airflow;

    private record Binding(String name, String project, String payload, String principal, String client, String receipt) {}

    ScheduledRunRegistry(Jdbi db, Airflow3Client airflow)
    {
        this.db = db;
        this.airflow = airflow;
    }

    // One parent DAG run can start many child runners. All must resolve to one workspace run ID.
    public static String workspaceRunId(String tenant, String jobId, String sourceRunId)
    {
        if (tenant == null || tenant.isBlank() || jobId == null || jobId.isBlank()
                || sourceRunId == null || !SCHEDULED.matcher(sourceRunId).matches()) {
            throw WorkspaceApiException.badRequest("INVALID_SCHEDULED_RUN", "请提供有效的周期运行标识");
        }
        String identity = WorkspaceJson.write(List.of(tenant, jobId, sourceRunId));
        return "run-" + ApprovalStore.sha256Hex(identity).substring(0, 36);
    }

    public static boolean matches(String tenant, String jobId, String runId, String sourceRunId)
    {
        return tenant != null && !tenant.isBlank() && jobId != null && !jobId.isBlank()
                && sourceRunId != null && SCHEDULED.matcher(sourceRunId).matches()
                && workspaceRunId(tenant, jobId, sourceRunId).equals(runId);
    }

    String register(GitReleaseService git, String tenant, String jobId, String approvalId, String sha, String sourceRunId, String clientId,
            boolean allowTerminal)
    {
        String id = workspaceRunId(tenant, jobId, sourceRunId);
        Binding bound = db.withHandle(h -> binding(h, tenant, jobId, approvalId, sha, id, false));
        if (clientId == null || clientId.isBlank() || !clientId.equals(bound.client())) throw changed();
        JsonNode payload = WorkspaceJson.tryParse(bound.payload());
        boolean assetRun = sourceRunId.startsWith("asset_triggered__");
        boolean triggerAllowed = payload != null && (assetRun
                ? JobAssets.parse(payload.get("triggerConfig")).hasAssetTrigger()
                : !payload.path("scheduleCron").asText("").isBlank());
        if (!ApprovalStore.sha256Hex(bound.payload()).equals(sha) || payload == null
                || !EtlRelease.VERSION.equals(payload.path("version").textValue())
                || !triggerAllowed
                || !bound.principal().equals(payload.path("servicePrincipalId").textValue())
                || !bound.client().equals(payload.path("servicePrincipalClientId").textValue())) throw changed();
        String triggerType = assetRun ? "ASSET" : "SCHEDULED";
        // Verify the deployed DAG only on first registration. A later node may run after a new
        // release has changed the job's pointer, service principal and current Airflow bundle.
        String dagId = EtlRelease.gitDagId(tenant, jobId);
        String bundle = payload.path("bundle").textValue();
        String version;
        if (bound.receipt() == null) {
            EtlRelease release = git.release(Map.of("id", jobId, "tenantId", tenant, "projectId", bound.project()),
                    approvalId, sha, payload);
            version = airflow.verifyDag(release.dagId(), release.bundle(), sha).bundleVersion();
        }
        else {
            JsonNode tasks = WorkspaceJson.tryParse(bound.receipt());
            if (tasks == null || !tasks.isArray() || tasks.size() != 1
                    || !tenant.equals(payload.path("tenant").textValue()) || !jobId.equals(payload.path("jobId").textValue())
                    || !dagId.equals(payload.path("dagId").textValue()) || payload.path("repositoryId").asText("").isBlank()
                    || !sourceRunId.equals(tasks.get(0).path("airflowRunId").textValue())) throw changed();
            version = tasks.get(0).path("bundleVersion").textValue();
        }
        Airflow3Client.ScheduledRun remote = airflow.getScheduledRun(dagId, bundle, version, sourceRunId);
        boolean terminal = "success".equals(remote.state()) || "failed".equals(remote.state());
        if (terminal) {
            if (!allowTerminal || remote.finishedAt() == null || remote.finishedAt().isBefore(remote.startedAt())) throw changed();
        }
        else if (!"running".equals(remote.state()) || remote.finishedAt() != null) throw changed();
        String status = terminal ? ("success".equals(remote.state()) ? "SUCCEEDED" : "FAILED") : "RUNNING";

        Integer offset = JobBusinessDate.offset(payload.path("tasks"));
        String date = offset == null ? null : JobBusinessDate.parse(remote.intervalEnd()
                .atZone(ZoneId.of(payload.path("timezone").asText())).toLocalDate().plusDays(offset).toString()).toString();
        db.useTransaction(h -> {
            Binding current = binding(h, tenant, jobId, approvalId, sha, id, true);
            if (!current.payload().equals(bound.payload())
                    || (bound.receipt() != null && current.receipt() == null)
                    || (current.receipt() == null && !current.project().equals(bound.project()))
                    || !current.principal().equals(bound.principal()) || !current.client().equals(bound.client())) throw changed();
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskName", current.name());
            task.put("scheduler", "AIRFLOW3");
            task.put("status", "RUNNING");
            task.put("approvalId", approvalId);
            task.put("payloadSha256", sha);
            task.put("airflowDagId", dagId);
            task.put("airflowRunId", sourceRunId);
            task.put("airflowState", "running");
            task.put("bundleVersion", version);
            if (date != null) task.put("businessDate", date);

            if (!terminal && current.receipt() == null && date != null && h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_job_run WHERE tenant=:t AND job_id=:j AND id<>:id
                              AND status IN ('QUEUED','RUNNING')
                              AND CAST(task_results_json AS jsonb)->0->>'businessDate'=:day)
                            """).bind("t", tenant).bind("j", jobId).bind("id", id)
                    .bind("day", date).mapTo(Boolean.class).one()) {
                throw new WorkspaceApiException(409, "JOB_DATE_IN_PROGRESS", "该业务日期已有排队中或运行中的任务");
            }
            int inserted = current.receipt() != null ? 0 : h.createUpdate("""
                            INSERT INTO ws_job_run (id,tenant,job_id,job_name,git_release_id,
                                trigger_type,triggered_by,status,started_at,task_results_json)
                            VALUES (:id,:t,:j,:name,:release,:trigger,'airflow','RUNNING',:start,:tasks)
                            ON CONFLICT (id) DO NOTHING
                            """).bind("id", id).bind("t", tenant).bind("j", jobId).bind("trigger", triggerType)
                    .bind("name", current.name()).bind("release", approvalId)
                    .bind("start", remote.startedAt().atOffset(ZoneOffset.UTC))
                    .bind("tasks", WorkspaceJson.write(List.of(task))).execute();
            if (inserted == 0 && !h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_job_run WHERE id=:id AND tenant=:t AND job_id=:j
                               AND trigger_type=:trigger AND git_release_id=:release
                               AND (status='RUNNING' OR status=:status)
                               AND triggered_by='airflow' AND started_at=:start
                               AND jsonb_array_length(CAST(task_results_json AS jsonb))=1
                               AND CAST(task_results_json AS jsonb)->0->>'status'=status
                               AND CAST(task_results_json AS jsonb)->0->>'airflowState'=CASE
                                   WHEN status='RUNNING' THEN 'running' ELSE :state END
                               AND ((CAST(task_results_json AS jsonb)->0) - 'taskName' - 'status' - 'airflowState')
                                   =(CAST(:task AS jsonb) - 'taskName' - 'status' - 'airflowState')
                               FOR UPDATE)
                            """).bind("id", id).bind("t", tenant).bind("j", jobId).bind("release", approvalId)
                    .bind("trigger", triggerType)
                    .bind("start", remote.startedAt().atOffset(ZoneOffset.UTC))
                    .bind("status", status).bind("state", remote.state())
                    .bind("task", WorkspaceJson.write(task)).mapTo(Boolean.class).one()) {
                throw changed();
            }
            int completed = 0;
            if (terminal) {
                // A finish notification can be the first one received. Never expose an intermediate running row.
                completed = h.createUpdate("""
                                UPDATE ws_job_run SET status=:status, finished_at=:finish, duration_ms=:elapsed,
                                    task_results_json=CAST(jsonb_build_array((CAST(task_results_json AS jsonb)->0) ||
                                        jsonb_build_object('status', CAST(:status AS text), 'airflowState', CAST(:state AS text))) AS text)
                                WHERE id=:id AND tenant=:t AND job_id=:job AND status='RUNNING'
                                """).bind("id", id).bind("t", tenant).bind("job", jobId)
                        .bind("status", status).bind("state", remote.state())
                        .bind("finish", remote.finishedAt().atOffset(ZoneOffset.UTC))
                        .bind("elapsed", java.time.Duration.between(remote.startedAt(), remote.finishedAt()).toMillis()).execute();
            }
            if (inserted == 1 || completed == 1) EngineeringStore.refreshSummary(h, tenant, jobId, id);
        });
        return id;
    }

    private static Binding binding(Handle h, String tenant, String jobId, String approvalId, String sha, String id, boolean lock)
    {
        return h.createQuery("""
                        SELECT j.name, j.project_id, a.payload_json, p.id, p.oauth_client_id, r.task_results_json
                        FROM ws_job j JOIN ws_approval a ON a.tenant=j.tenant AND a.git_job_id=j.id
                        LEFT JOIN ws_job_run r ON r.id=:run
                        JOIN ws_principal p ON p.tenant=j.tenant AND p.id=CASE WHEN r.id IS NULL
                            THEN j.service_principal_id ELSE CAST(a.payload_json AS jsonb)->>'servicePrincipalId' END
                        WHERE j.tenant=:t AND j.id=:j AND a.id=:approval AND a.payload_sha256=:sha
                          AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                          AND p.kind='SERVICE_PRINCIPAL' AND p.status='ACTIVE'
                          AND ((r.id IS NULL AND a.id=j.approved_approval_id AND a.payload_sha256=j.approved_payload_sha256)
                            OR (r.tenant=j.tenant AND r.job_id=j.id AND r.trigger_type IN ('SCHEDULED', 'ASSET')
                                AND r.git_release_id=a.id AND r.status IN ('RUNNING','SUCCEEDED','FAILED') AND r.triggered_by='airflow'))
                        """ + (lock ? " FOR UPDATE OF j FOR SHARE OF a, p" : ""))
                .bind("t", tenant).bind("j", jobId).bind("approval", approvalId).bind("sha", sha).bind("run", id)
                .map((rs, ctx) -> new Binding(rs.getString(1), str(rs.getString(2)), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6))).findOne().orElseThrow(ScheduledRunRegistry::changed);
    }

    private static WorkspaceApiException changed()
    {
        return new WorkspaceApiException(409, "SCHEDULED_RUN_UNVERIFIED", "周期运行状态或已发布版本、项目和服务主体绑定不匹配");
    }
}
