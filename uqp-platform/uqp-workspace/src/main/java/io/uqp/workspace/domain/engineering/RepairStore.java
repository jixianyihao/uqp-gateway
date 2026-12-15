package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore.TimelineBinding;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.GitReleaseService;
import io.uqp.workspace.support.JobAccess;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.uqp.workspace.support.StoreSupport.newId;
import static io.uqp.workspace.support.StoreSupport.str;

/** Queue and lineage are committed together. No scheduler or user data calls under the job lock. */
final class RepairStore
{
    private final Jdbi db;

    RepairStore(Jdbi db)
    {
        this.db = db;
    }

    private record Source(String id, String job, String name, String approval, String sha, String date) {}

    // Lock in the same order as manual launches, backfills and run completion. Hold the source
    // until its foreign key is written to avoid a concurrent retention delete.
    private static Source lockSource(Handle h, AuthenticatedUser user, String runId)
    {
        String jobId = str(EngineeringStore.visibleRun(h, user, runId).get("job_id"));
        var job = JobAccess.lockJob(h, user, jobId, JobAccess.Action.DISPATCH);
        var row = h.createQuery("""
                        SELECT trigger_type, git_release_id, task_results_json FROM ws_job_run
                        WHERE id=:id AND job_id=:job AND tenant=:tenant FOR SHARE
                        """).bind("id", runId).bind("job", jobId).bind("tenant", user.tenant()).mapToMap()
                .findOne().orElseThrow(() -> WorkspaceApiException.notFound("运行记录不存在或不可见"));
        if ("REPAIR".equals(row.get("trigger_type")) || runId.startsWith("run-fix-")) throw unavailable();
        JsonNode results = WorkspaceJson.tryParse(str(row.get("task_results_json")));
        if (results == null || !results.isArray() || results.size() != 1) throw unavailable();
        JsonNode task = results.get(0);
        return new Source(runId, jobId, str(job.get("name")), str(row.get("git_release_id")),
                task.path("payloadSha256").asText(""), task.path("businessDate").asText(""));
    }

    public Map<String, Object> replay(AuthenticatedUser user, String runId, UUID requestKey,
            List<String> selectedKeys, List<String> effectiveKeys, String previewSha256)
    {
        return db.inTransaction(h -> replay(h, user, lockSource(h, user, runId), requestKey, selectedKeys, effectiveKeys, previewSha256));
    }

    // Replay uses the original request and version. A later publication must not produce a new run.
    private static Map<String, Object> replay(Handle h, AuthenticatedUser user, Source source, UUID key,
            List<String> selected, List<String> effective, String previewSha256)
    {
        var saved = h.createQuery("""
                        SELECT f.request_sha256, CAST(f.selected_keys AS text) AS selected, CAST(f.effective_keys AS text) AS effective,
                               r.id, r.triggered_by, r.git_release_id, r.task_results_json
                        FROM ws_job_repair f LEFT JOIN ws_job_run r ON r.id=f.repair_run_id AND r.trigger_type='REPAIR'
                           AND r.tenant=:tenant AND r.job_id=:job
                        WHERE f.source_run_id=:source AND f.request_key=:key
                        """).bind("tenant", user.tenant()).bind("job", source.job)
                .bind("source", source.id).bind("key", key).mapToMap().findOne().orElse(null);
        if (saved == null) return null;
        JsonNode tasks = WorkspaceJson.tryParse(str(saved.get("task_results_json")));
        if (!user.account().equals(saved.get("triggered_by")) || !source.approval.equals(saved.get("git_release_id"))
                || tasks == null || !tasks.isArray() || tasks.size() != 1) throw conflict();
        JsonNode task = tasks.get(0);
        if (!source.id.equals(task.path("sourceRunId").textValue()) || !source.sha.equals(task.path("payloadSha256").textValue())
                || !source.date.equals(task.path("businessDate").asText(""))
                || !task.path("selectedKeys").equals(WorkspaceJson.tryParse(str(saved.get("selected"))))
                || !task.path("effectiveKeys").equals(WorkspaceJson.tryParse(str(saved.get("effective"))))
                || !selected.equals(keys(task, "selectedKeys")) || !effective.equals(keys(task, "effectiveKeys"))
                || !task.path("inheritedKeys").isArray() || previewSha256 == null
                || !previewSha256.equals(saved.get("request_sha256"))
                || !requestHash(user.tenant(), user.account(), source.job, source.id, source.approval, source.sha,
                        source.date, selected, effective, keys(task, "inheritedKeys"), task.path("evidenceSha256").asText(""))
                        .equals(previewSha256)) throw conflict();
        return Map.of("runId", saved.get("id"), "sourceRunId", source.id, "created", false);
    }

    static String requestHash(String tenant, String account, String jobId, String sourceRunId, String approvalId,
            String payloadSha256, String businessDate, List<String> selectedKeys, List<String> effectiveKeys,
            List<String> inheritedKeys, String evidenceSha256)
    {
        return ApprovalStore.sha256Hex(WorkspaceJson.write(List.of(tenant, account, jobId, sourceRunId, approvalId,
                payloadSha256, businessDate, selectedKeys, effectiveKeys, inheritedKeys, evidenceSha256)));
    }

    Map<String, Object> enqueue(AuthenticatedUser user, String ip, String runId, TimelineBinding binding, UUID requestKey,
            List<String> selectedKeys, List<String> effectiveKeys, List<String> inheritedKeys, String evidenceSha256)
    {
        if (evidenceSha256 == null || !evidenceSha256.matches("[a-f0-9]{64}")) throw unavailable();
        String digest = requestHash(user.tenant(), user.account(), binding.jobId(), runId, binding.approvalId(),
                binding.payloadSha256(), binding.businessDate(), selectedKeys, effectiveKeys, inheritedKeys, evidenceSha256);
        return db.inTransaction(h -> {
            var source = lockSource(h, user, runId);
            var previous = replay(h, user, source, requestKey, selectedKeys, effectiveKeys, digest);
            if (previous != null) return previous;
            var current = EngineeringStore.repairBinding(h, user, runId);
            if (!current.repairEnabled() || !current.equals(binding)) throw unavailable();
            var excluded = checkScope(current.dependencies(), selectedKeys, effectiveKeys, inheritedKeys);
            if (h.createQuery("""
                            SELECT EXISTS (SELECT 1 FROM ws_job_repair f JOIN ws_job_run r ON r.id=f.repair_run_id
                            WHERE f.source_run_id=:source AND r.tenant=:tenant AND r.job_id=:job AND r.status IN ('QUEUED','RUNNING'))
                            """).bind("source", runId).bind("tenant", user.tenant()).bind("job", source.job)
                    .mapTo(Boolean.class).one()) throw inProgress();
            requireAvailable(h, user.tenant(), source.job, source.date, true);

            String id = newId("run-fix");
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("scheduler", "AIRFLOW3");
            task.put("taskName", source.name);
            task.put("status", "QUEUED");
            task.put("approvalId", source.approval);
            task.put("payloadSha256", source.sha);
            task.put("airflowDagId", current.dagId());
            task.put("airflowRunId", "uqp_" + id);
            task.put("repairProtocol", GitReleaseService.REPAIR_PROTOCOL);
            task.put("sourceRunId", source.id);
            task.put("sourceDagRunId", current.dagRunId());
            if (!source.date.isEmpty()) task.put("businessDate", source.date);
            task.put("selectedKeys", selectedKeys);
            task.put("effectiveKeys", effectiveKeys);
            task.put("inheritedKeys", inheritedKeys);
            task.put("excludedKeys", excluded);
            task.put("evidenceSha256", evidenceSha256);
            h.execute("""
                            INSERT INTO ws_job_run (id, job_id, job_name, tenant, triggered_by, trigger_type, status,
                                started_at, task_results_json, git_release_id)
                            VALUES (?, ?, ?, ?, ?, 'REPAIR', 'QUEUED', clock_timestamp(), ?, ?)
                            """, id, source.job, source.name, user.tenant(), user.account(), WorkspaceJson.write(List.of(task)), source.approval);
            h.execute("""
                            INSERT INTO ws_job_repair (repair_run_id, source_run_id, request_key, request_sha256, selected_keys, effective_keys)
                            VALUES (?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb))
                            """, id, source.id, requestKey, digest, WorkspaceJson.write(selectedKeys), WorkspaceJson.write(effectiveKeys));
            h.execute("""
                            INSERT INTO ws_audit_log (tenant,account,action,resource_kind,resource_id,client_ip,approval_id,detail_json)
                            VALUES (?,?,'JOB_REPAIR','job_run',?,?,?,?)
                            """, user.tenant(), user.account(), id, str(ip), source.approval,
                    WorkspaceJson.write(Map.of("sourceRunId", source.id, "jobId", source.job, "effectiveCount", effectiveKeys.size())));
            EngineeringStore.refreshSummary(h, user.tenant(), source.job, id);
            return Map.of("runId", id, "sourceRunId", source.id, "created", true);
        });
    }

    // Approved operator input cannot add a sibling, omit a descendant or bypass a required parent.
    static List<String> checkScope(Map<String, List<String>> graph, List<String> selected, List<String> effective,
            List<String> inherited)
    {
        var affected = new HashSet<>(selected);
        if (selected.isEmpty() || !graph.keySet().stream().filter(affected::contains).toList().equals(selected)) throw unavailable();
        graph.forEach((node, parents) -> {
            if (parents.stream().anyMatch(affected::contains)) affected.add(node);
        });
        if (!graph.keySet().stream().filter(affected::contains).toList().equals(effective)
                || !RepairImpact.inherited(graph, effective).equals(inherited)) throw unavailable();
        affected.addAll(inherited);
        return graph.keySet().stream().filter(key -> !affected.contains(key)).toList();
    }

    /** Under the parent job lock. Ordinary undated launches keep their existing concurrency. */
    static void requireAvailable(Handle h, String tenant, String jobId, String day, boolean repair)
    {
        if (h.createQuery("""
                        SELECT EXISTS (SELECT 1 FROM ws_job_run WHERE tenant=:tenant AND job_id=:job
                            AND status IN ('QUEUED','RUNNING') AND (:allRuns OR trigger_type='REPAIR')
                            AND COALESCE(CAST(task_results_json AS jsonb)->0->>'businessDate','')=:day)
                        """).bind("tenant", tenant).bind("job", jobId).bind("day", day)
                .bind("allRuns", repair || !day.isEmpty()).mapTo(Boolean.class).one()) {
            if (day.isEmpty()) throw inProgress();
            throw new WorkspaceApiException(409, "JOB_DATE_IN_PROGRESS", "该业务日期已有排队中或运行中的任务");
        }
    }

    private static List<String> keys(JsonNode task, String field)
    {
        return task.path(field).valueStream().map(JsonNode::textValue).toList();
    }

    /** Only expose typed keys and the source ID. Never project internal evidence or the scheduler payload. */
    static void project(Map<String, Object> row, JsonNode task)
    {
        String source = task.path("sourceRunId").textValue();
        if (source == null || !source.matches("[a-zA-Z0-9_-]{1,40}")) return;
        var projection = new LinkedHashMap<String, Object>();
        projection.put("sourceRunId", source);
        for (String field : List.of("selectedKeys", "effectiveKeys", "inheritedKeys", "excludedKeys")) {
            if (!task.path(field).isArray()) return;
            List<String> keys = keys(task, field);
            if (!keys.stream().allMatch(JobGraph::validKey)) return;
            projection.put(field, keys);
        }
        row.putAll(projection);
    }

    private static WorkspaceApiException conflict()
    {
        return new WorkspaceApiException(409, "REQUEST_ID_CONFLICT", "该修复请求编号已用于其他内容，请核对原申请");
    }

    private static WorkspaceApiException unavailable()
    {
        return new WorkspaceApiException(409, "JOB_REPAIR_UNAVAILABLE", "原运行、发布版本或修复范围发生变化，请重新预览");
    }

    private static WorkspaceApiException inProgress()
    {
        return new WorkspaceApiException(409, "REPAIR_IN_PROGRESS", "该运行范围已有任务在排队或运行中");
    }
}
