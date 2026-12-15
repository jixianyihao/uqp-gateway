package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitReleaseService;
import org.jdbi.v3.core.Handle;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.str;

/** Rebuild the immutable dispatch plan from the two runs, the release and the confirmed scope. */
public final class RepairGuard
{
    private RepairGuard() {}

    private static final Set<String> FIELDS = Set.of("tenant", "jobId", "approvalId", "payloadSha256",
            "servicePrincipalClientId", "taskKey", "sourceRunId", "businessDate");

    private record Scope(String tenant, String job, String approval, String sha, String client, String day,
            List<String> effective, List<String> inherited, List<String> excluded) {}

    public static boolean valid(Handle h, String runId)
    {
        try {
            verify(h, runId);
            return true;
        }
        catch (WorkspaceApiException invalid) {
            return false;
        }
    }

    static Map<String, String> decision(Handle h, JsonNode request)
    {
        String source = request.path("sourceRunId").asText("");
        String key = request.path("taskKey").textValue();
        if (request.size() != FIELDS.size() || FIELDS.stream().anyMatch(f -> !request.path(f).isTextual())
                || !source.matches("uqp_run-fix-[0-9a-f]{12}") || !JobGraph.validKey(key)) {
            throw WorkspaceApiException.badRequest("INVALID_REPAIR_DECISION", "需要提供修复运行、节点和发布标识");
        }
        Scope scope = verify(h, source.substring(4));
        if (!scope.tenant.equals(request.get("tenant").textValue()) || !scope.job.equals(request.get("jobId").textValue())
                || !scope.approval.equals(request.get("approvalId").textValue()) || !scope.sha.equals(request.get("payloadSha256").textValue())
                || !scope.client.equals(request.get("servicePrincipalClientId").textValue())
                || !scope.day.equals(request.get("businessDate").textValue())) throw mismatch();
        String action;
        if (scope.effective.contains(key)) action = "EXECUTE";
        else if (scope.inherited.contains(key)) action = "INHERIT";
        else if (scope.excluded.contains(key)) action = "EXCLUDE";
        else throw mismatch();
        return Map.of("sourceRunId", source, "taskKey", key, "action", action);
    }

    private static Scope verify(Handle h, String runId)
    {
        if (!runId.matches("run-fix-[0-9a-f]{12}")) throw mismatch();
        var row = h.createQuery("""
                        SELECT r.tenant, r.job_id, r.git_release_id, r.triggered_by, r.task_results_json,
                               x.source_run_id, x.request_sha256, CAST(x.selected_keys AS text) AS selected,
                               CAST(x.effective_keys AS text) AS effective, s.task_results_json AS source_results,
                               a.payload_json, a.payload_sha256, p.oauth_client_id
                        FROM ws_job_repair x JOIN ws_job_run r ON r.id=x.repair_run_id
                        JOIN ws_job_run s ON s.id=x.source_run_id AND s.tenant=r.tenant AND s.job_id=r.job_id
                             AND s.git_release_id=r.git_release_id AND s.status='FAILED' AND s.trigger_type<>'REPAIR'
                        JOIN ws_approval a ON a.tenant=r.tenant AND a.git_job_id=r.job_id AND a.id=r.git_release_id
                             AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                        JOIN ws_principal p ON p.tenant=r.tenant AND p.id=(CAST(a.payload_json AS jsonb)->>'servicePrincipalId')
                             AND p.kind='SERVICE_PRINCIPAL' AND p.status='ACTIVE'
                        WHERE r.id=:id AND r.status='RUNNING' AND r.trigger_type='REPAIR'
                        """).bind("id", runId).mapToMap().findOne().orElseThrow(RepairGuard::mismatch);
        String tenant = str(row.get("tenant"));
        String job = str(row.get("job_id"));
        String source = str(row.get("source_run_id"));
        String approval = str(row.get("git_release_id"));
        String sha = str(row.get("payload_sha256"));
        String client = str(row.get("oauth_client_id"));
        String payload = str(row.get("payload_json"));
        String dag = EtlRelease.gitDagId(tenant, job);
        JsonNode release = parse(payload);
        JsonNode task = single(row.get("task_results_json"));
        JsonNode original = single(row.get("source_results"));
        String day = original.path("businessDate").asText("");
        if (!sha.equals(ApprovalStore.sha256Hex(payload)) || !EtlRelease.VERSION.equals(release.path("version").textValue())
                || !GitReleaseService.REPAIR_PROTOCOL.equals(release.path("repairProtocol").textValue())
                || !GitReleaseService.REPAIR_PROTOCOL.equals(task.path("repairProtocol").textValue())
                || !job.equals(release.path("jobId").textValue()) || !tenant.equals(release.path("tenant").textValue())
                || !client.equals(release.path("servicePrincipalClientId").textValue()) || client.isBlank()
                || !dag.equals(release.path("dagId").textValue()) || !source.equals(task.path("sourceRunId").textValue())
                || !("uqp_" + runId).equals(task.path("airflowRunId").textValue())
                || !task.path("sourceDagRunId").equals(original.path("airflowRunId"))
                || !"failed".equals(original.path("airflowState").textValue())
                || !"RUNNING".equals(task.path("status").textValue())
                || !"FAILED".equals(original.path("status").textValue())) throw mismatch();
        for (var item : List.of(task, original)) {
            if (!dag.equals(item.path("airflowDagId").textValue()) || !"AIRFLOW3".equals(item.path("scheduler").textValue())
                    || !approval.equals(item.path("approvalId").textValue()) || !sha.equals(item.path("payloadSha256").textValue())
                    || !day.equals(item.path("businessDate").asText(""))) throw mismatch();
        }
        var graph = JobGraph.parse(release.path("tasks"));
        if (!graph.explicit()) throw mismatch();
        var dependencies = new LinkedHashMap<String, List<String>>();
        for (int i : graph.order()) dependencies.put(graph.key(i), graph.parents(i));
        var selected = keys(parse(row.get("selected")));
        var effective = keys(parse(row.get("effective")));
        var inherited = RepairImpact.inherited(dependencies, effective);
        var excluded = RepairStore.checkScope(dependencies, selected, effective, inherited);
        if (!selected.equals(keys(task.path("selectedKeys"))) || !effective.equals(keys(task.path("effectiveKeys")))
                || !inherited.equals(keys(task.path("inheritedKeys"))) || !excluded.equals(keys(task.path("excludedKeys")))) throw mismatch();

        // A newer job version must not retarget a running repair. Recheck only its original tenant binding and proof.
        String evidence = RepairEvidence.digest(tenant, job, source, approval, sha, client, day, inherited);
        String hash = RepairStore.requestHash(tenant, str(row.get("triggered_by")), job, source, approval, sha, day,
                selected, effective, inherited, evidence);
        if (!hash.equals(row.get("request_sha256")) || !evidence.equals(task.path("evidenceSha256").textValue())) throw mismatch();
        return new Scope(tenant, job, approval, sha, client, day, effective, inherited, excluded);
    }

    private static JsonNode parse(Object raw)
    {
        var node = WorkspaceJson.tryParse(str(raw));
        if (node == null) throw mismatch();
        return node;
    }

    private static JsonNode single(Object raw)
    {
        var list = parse(raw);
        if (!list.isArray() || list.size() != 1 || !list.get(0).isObject()) throw mismatch();
        return list.get(0);
    }

    private static List<String> keys(JsonNode array)
    {
        if (!array.isArray()) throw mismatch();
        var result = array.valueStream().map(JsonNode::textValue).toList();
        if (!result.stream().allMatch(JobGraph::validKey)) throw mismatch();
        return result;
    }

    private static WorkspaceApiException mismatch()
    {
        return new WorkspaceApiException(409, "REPAIR_BINDING_MISMATCH", "修复运行、发布版本或节点范围不匹配");
    }
}
