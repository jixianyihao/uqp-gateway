package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.Airflow3Client;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobBusinessDate;
import io.uqp.workspace.domain.engineering.JobGraph;
import io.uqp.workspace.domain.engineering.RepairGuard;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.str;

/** Backfills and repairs share one claim per job, the original Git approval and tenant service identity. */
final class GitBackfillDispatcher
{
    private static final Logger log = LoggerFactory.getLogger(GitBackfillDispatcher.class);
    private final Jdbi db;
    private final EngineeringStore jobs;
    private String afterJob = "";

    private record Job(String tenant, String id) {}

    private record Run(Job job, String id, String approval, String trigger, JsonNode task) {}

    private record Binding(String project, String principal, String payload) {}

    GitBackfillDispatcher(Jdbi db, EngineeringStore jobs)
    {
        this.db = db;
        this.jobs = jobs;
    }

    void dispatch(GitReleaseService git)
    {
        // Rotate even when the first jobs are locked or have many dates left. Job IDs are globally unique.
        List<Job> ready = db.withHandle(h -> h.createQuery("""
                        SELECT r.tenant, r.job_id FROM ws_job_run r
                        WHERE r.trigger_type IN ('BACKFILL','REPAIR') AND r.status='QUEUED' AND r.git_release_id IS NOT NULL
                          AND NOT EXISTS (SELECT 1 FROM ws_job_run a WHERE a.tenant=r.tenant
                                          AND a.job_id=r.job_id AND a.status='RUNNING')
                        GROUP BY r.tenant, r.job_id ORDER BY (r.job_id <= :after), r.job_id LIMIT 8
                        """).bind("after", afterJob)
                .map((rs, ctx) -> new Job(rs.getString(1), rs.getString(2))).list());
        for (Job job : ready) {
            if (Thread.currentThread().isInterrupted()) return;
            afterJob = job.id();
            try {
                Run run = claim(job);
                if (run != null) update(run, submit(git, run));
            }
            catch (RuntimeException failure) {
                // A committed claim remains RUNNING for reconciliation, never eligible for another POST.
                log.warn("Queued Git run refresh failed for job {} ({})", job.id(), failure.getClass().getSimpleName());
            }
        }
    }

    private Run claim(Job job)
    {
        return db.inTransaction(h -> {
            // Same parent-first lock order as manual runs and batch creation. Recheck after locking.
            if (h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:job FOR UPDATE SKIP LOCKED")
                    .bind("t", job.tenant()).bind("job", job.id()).mapTo(String.class).findOne().isEmpty()) return null;
            Run run = h.createQuery("""
                            WITH next_run AS (
                                SELECT id FROM ws_job_run
                                WHERE tenant=:t AND job_id=:job AND trigger_type IN ('BACKFILL','REPAIR')
                                  AND status='QUEUED' AND git_release_id IS NOT NULL
                                  AND NOT EXISTS (SELECT 1 FROM ws_job_run WHERE tenant=:t AND job_id=:job AND status='RUNNING')
                                ORDER BY started_at, CAST(task_results_json AS jsonb)->0->>'businessDate', id
                                LIMIT 1 FOR UPDATE SKIP LOCKED
                            )
                            UPDATE ws_job_run r SET status='RUNNING', started_at=clock_timestamp(),
                                task_results_json=CAST(jsonb_set(CAST(r.task_results_json AS jsonb), '{0,status}', '"RUNNING"') AS TEXT)
                            FROM next_run n WHERE r.id=n.id AND r.status='QUEUED'
                            RETURNING r.id, r.git_release_id, r.trigger_type, r.task_results_json
                            """).bind("t", job.tenant()).bind("job", job.id())
                    .map((rs, ctx) -> new Run(job, rs.getString(1), rs.getString(2), rs.getString(3),
                            WorkspaceJson.tryParse(rs.getString(4)).path(0)))
                    .findOne().orElse(null);
            if (run != null) EngineeringStore.refreshSummary(h, job.tenant(), job.id(), run.id());
            return run;
        });
    }

    private Binding binding(Run run, String sha)
    {
        Job job = run.job();
        return db.withHandle(h -> h.createQuery("""
                        SELECT j.project_id, j.service_principal_id, a.payload_json
                        FROM ws_job j JOIN ws_approval a ON a.tenant=j.tenant AND a.git_job_id=j.id
                          AND a.id=j.approved_approval_id AND a.payload_sha256=j.approved_payload_sha256
                        WHERE j.tenant=:t AND j.id=:job AND a.id=:approval AND a.payload_sha256=:sha
                          AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                        """).bind("t", job.tenant()).bind("job", job.id()).bind("approval", run.approval()).bind("sha", sha)
                .map((rs, ctx) -> new Binding(rs.getString(1), rs.getString(2), rs.getString(3))).findOne().orElse(null));
    }

    // A damaged repair row must never reach Airflow as an ordinary whole-job backfill.
    static LocalDate queuedDate(String trigger, String runId, JsonNode payload, JsonNode task)
    {
        boolean repair = "REPAIR".equals(trigger);
        JsonNode tasks = payload.path("tasks");
        if (repair) {
            if (!runId.matches("run-fix-[0-9a-f]{12}")
                    || !GitReleaseService.REPAIR_PROTOCOL.equals(payload.path("repairProtocol").textValue())
                    || !GitReleaseService.REPAIR_PROTOCOL.equals(task.path("repairProtocol").textValue())
                    || !JobGraph.parse(tasks).explicit() || task.has("from") || task.has("to")) throw invalid();
            if (JobBusinessDate.offset(tasks) == null) {
                if (task.has("businessDate")) throw invalid();
                return null;
            }
        }
        else if (!"BACKFILL".equals(trigger) || runId.startsWith("run-fix") || task.has("repairProtocol") || task.has("sourceRunId")
                || JobBusinessDate.offset(tasks) == null) throw invalid();
        // A repair uses the source's final business day. Never apply the release offset twice.
        LocalDate date = JobBusinessDate.parse(task.path("businessDate").textValue());
        if (task.has("from") || task.has("to")) {
            LocalDate first = JobBusinessDate.parse(task.path("from").textValue());
            LocalDate last = JobBusinessDate.parse(task.path("to").textValue());
            if (date.isBefore(first) || date.isAfter(last) || last.isAfter(first.plusDays(30))
                    || task.path("skipped").has(date.toString())) throw invalid();
        }
        return date;
    }

    private static WorkspaceApiException invalid()
    {
        return WorkspaceApiException.badRequest("INVALID_QUEUED_RUN", "排队任务与发布版本或业务日期不匹配");
    }

    private boolean verifiedClaim(Run run)
    {
        // Check the exact claimed task and its evidence in one snapshot. Call Airflow after the transaction.
        return db.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> {
            boolean repair = "REPAIR".equals(run.trigger());
            boolean matches = h.createQuery("""
                            SELECT EXISTS (
                              SELECT 1 FROM ws_job_run r JOIN ws_job j ON j.id=r.job_id AND j.tenant=r.tenant
                              WHERE r.id=:id AND r.job_id=:job AND r.tenant=:tenant AND r.status='RUNNING'
                                AND r.trigger_type=:trigger AND r.git_release_id=:approval
                                AND j.approved_approval_id=r.git_release_id AND j.approved_payload_sha256=:sha
                                AND CAST(r.task_results_json AS jsonb)=CAST(:tasks AS jsonb)
                                AND EXISTS (SELECT 1 FROM ws_job_repair f WHERE f.repair_run_id=r.id)=:repair
                            )
                            """).bind("id", run.id()).bind("job", run.job().id()).bind("tenant", run.job().tenant())
                    .bind("trigger", run.trigger()).bind("approval", run.approval())
                    .bind("sha", run.task().get("payloadSha256").textValue())
                    .bind("tasks", WorkspaceJson.write(List.of(run.task()))).bind("repair", repair)
                    .mapTo(Boolean.class).one();
            return matches && (!repair || RepairGuard.valid(h, run.id()));
        });
    }

    private String submit(GitReleaseService git, Run run)
    {
        Job job = run.job();
        JsonNode task = run.task();
        EtlRelease release;
        LocalDate date;
        try {
            String sha = task.path("payloadSha256").asText("");
            Binding binding = binding(run, sha);
            if (binding == null || !ApprovalStore.sha256Hex(binding.payload()).equals(sha)) return "release_changed";
            JsonNode payload = WorkspaceJson.tryParse(binding.payload());
            if (payload == null || !EtlRelease.VERSION.equals(payload.path("version").textValue())
                    || !job.tenant().equals(payload.path("tenant").textValue())
                    || !str(binding.project()).equals(payload.path("projectId").asText(""))
                    || !str(binding.principal()).equals(payload.path("servicePrincipalId").textValue())
                    || !run.approval().equals(task.path("approvalId").textValue())
                    || !"AIRFLOW3".equals(task.path("scheduler").textValue())
                    || !("uqp_" + run.id()).equals(task.path("airflowRunId").textValue())
                    || !payload.path("dagId").asText().equals(task.path("airflowDagId").textValue())) return "release_changed";
            date = queuedDate(run.trigger(), run.id(), payload, task);
            // Verify the configured target and active principal without resolving drafts or personal grants.
            release = git.release(Map.of("tenantId", job.tenant(), "id", job.id(), "projectId", str(binding.project())),
                    run.approval(), sha, payload);
            if (!verifiedClaim(run)) return "dispatch_rejected";
        }
        catch (RuntimeException failure) {
            log.warn("Queued Git run preparation rejected for run {} ({})", run.id(), failure.getClass().getSimpleName());
            return "dispatch_rejected";
        }
        try {
            return git.trigger(release, run.id(), date).state();
        }
        catch (WorkspaceApiException failure) {
            return Airflow3Client.submissionFailureState(failure);
        }
        catch (RuntimeException failure) {
            log.warn("Queued Git run submission uncertain for run {} ({})", run.id(), failure.getClass().getSimpleName());
            return "unknown";
        }
    }

    private void update(Run run, String state)
    {
        Job job = run.job();
        if ("queued".equals(state) || "running".equals(state) || "unknown".equals(state)) {
            db.useHandle(h -> h.createUpdate("""
                            UPDATE ws_job_run SET task_results_json=CAST(jsonb_set(CAST(task_results_json AS jsonb),
                                '{0,airflowState}',to_jsonb(CAST(:state AS TEXT))) AS TEXT)
                            WHERE tenant=:t AND job_id=:job AND id=:run AND git_release_id=:approval AND status='RUNNING'
                            """).bind("state", state).bind("t", job.tenant()).bind("job", job.id())
                    .bind("run", run.id()).bind("approval", run.approval()).execute());
            return;
        }
        jobs.finishGitJobRun(job.tenant(), job.id(), run.id(), run.approval(), state);
    }
}
