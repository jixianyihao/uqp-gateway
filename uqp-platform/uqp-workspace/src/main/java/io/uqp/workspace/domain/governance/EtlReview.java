package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobGraph;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import io.uqp.workspace.store.WorkspaceStore;
import org.jdbi.v3.core.Handle;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.str;
import static io.uqp.workspace.support.StoreSupport.toInstant;

/** A release snapshot is evidence for comparison, never a source of SQL for the response. */
final class EtlReview
{
    private static final List<String> NODE_METADATA = List.of("name", "queryId", "engine", "cid", "catalog", "schema", "readOnly");
    private static final List<String> RELEASE_FIELDS = List.of("jobId", "version", "definitionSha256", "scheduleCron",
            "timezone", "maxRetries", "timeoutSec", "servicePrincipalId", "dagId");

    private EtlReview() {}

    private record Snapshot(JsonNode payload, JobGraph graph) {}

    /** The caller already locked a pending ticket. Approval rights do not imply access to the job's SQL. */
    static void requireApprovable(Handle h, String tenant, Map<String, Object> row)
    {
        if (row.get("git_job_id") != null) throw mismatch();
        var snapshot = verifiedSnapshot(tenant, row);
        requireJob(h, tenant, snapshot.payload().get("jobId").textValue(), true);
    }

    private static void requireJob(Handle h, String tenant, String jobId, boolean lock)
    {
        // Serialize a decision with deletion without reading any draft or granting the reviewer EDIT.
        if (h.createQuery("SELECT 1 FROM ws_job WHERE tenant=:tenant AND id=:id" + (lock ? " FOR KEY SHARE" : ""))
                .bind("tenant", tenant).bind("id", jobId).mapTo(Integer.class).findOne().isEmpty()) {
            throw new WorkspaceApiException(409, "JOB_UNAVAILABLE", "送审作业已不存在，无法批准，请驳回或撤回申请");
        }
    }

    static Map<String, Object> read(Handle h, AuthenticatedUser user, Map<String, Object> row)
    {
        var snapshot = verifiedSnapshot(user.tenant(), row);
        JsonNode release = snapshot.payload();
        String jobId = release.get("jobId").textValue();
        if ("PENDING".equals(row.get("status"))) requireJob(h, user.tenant(), jobId, false);
        var job = EngineeringStore.jobForReview(h, user, jobId);
        if (!jobId.equals(job.get("id")) || !user.tenant().equals(job.get("tenantId"))) throw mismatch();

        JsonNode submitted = release.get("tasks");
        JsonNode current = WorkspaceJson.MAPPER.valueToTree(job.get("tasks"));
        // An owner may have removed a reference to recover a job after unsharing. The
        // new job ACL alone must never restore access to that old review.
        Set<String> ids = new HashSet<>();
        for (JsonNode tasks : List.of(submitted, current)) {
            for (JsonNode task : tasks) {
                String query = task.path("queryId").asText("").trim();
                if (!query.isEmpty()) ids.add(query);
            }
        }
        var queries = WorkspaceStore.currentQueriesForReview(h, user, ids);
        boolean matches = release.get("definitionSha256").textValue().equals(EtlRelease.definitionHash(job))
                && current.isArray() && current.size() == submitted.size();
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < submitted.size(); i++) {
            var node = compare(i + 1, submitted.get(i), current.path(i), queries);
            matches &= "MATCHED".equals(node.get("status"));
            tasks.add(node);
        }
        // A matching child may still identify a changed parent. Only disclose the complete, current graph.
        if (matches && snapshot.graph().explicit()) {
            for (int i = 0; i < tasks.size(); i++) {
                tasks.get(i).put("taskKey", current.get(i).get("taskKey"));
                tasks.get(i).put("dependsOn", current.get(i).get("dependsOn"));
            }
        }
        if (matches && current.path(0).has("businessDateOffsetDays")) {
            for (int i = 0; i < tasks.size(); i++) {
                tasks.get(i).put("businessDateOffsetDays", current.get(i).get("businessDateOffsetDays"));
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("approvalId", row.get("id"));
        response.put("createdAt", toInstant(row.get("created_at")));
        response.put("payloadSha256", row.get("payload_sha256"));
        for (String key : RELEASE_FIELDS) response.put(key, release.get(key));
        response.put("definitionMatches", matches);
        response.put("tasks", tasks);
        return response;
    }

    private static Map<String, Object> compare(int index, JsonNode submitted, JsonNode current,
            Map<String, Map<String, Object>> queries)
    {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("index", index);
        node.put("status", "UNAVAILABLE");
        if (!current.isObject()) return node;
        Map<String, Object> resolved;
        try {
            resolved = JobTaskPreflight.resolveTask(current, index, queries::get);
        }
        catch (WorkspaceApiException e) {
            if ("EMPTY_TASK_SQL".equals(e.code())) return node;
            throw e;
        }
        JsonNode visible = WorkspaceJson.MAPPER.valueToTree(resolved);
        for (String key : NODE_METADATA) {
            if (visible.path(key).equals(submitted.get(key))) node.put(key, resolved.get(key));
        }
        if (visible.equals(submitted)) {
            node.put("status", "MATCHED");
            node.put("sql", resolved.get("sql"));
        }
        else {
            node.put("status", "CHANGED");
        }
        return node;
    }

    private static Snapshot verifiedSnapshot(String tenant, Map<String, Object> row)
    {
        String raw = str(row.get("payload_json"));
        String digest = str(row.get("payload_sha256"));
        if (!ApprovalStore.sha256Hex(raw).equals(digest)) throw mismatch();
        JsonNode p = WorkspaceJson.tryParse(raw);
        if (p == null || !p.isObject() || !raw.equals(ApprovalStore.canonicalJson(p))
                || !tenant.equals(row.get("tenant")) || !tenant.equals(p.path("tenant").textValue())
                || !EtlRelease.VERSION.equals(p.path("version").textValue())
                || !p.path("definitionSha256").asText("").matches("[0-9a-f]{64}")
                || !p.path("tasks").isArray() || p.get("tasks").isEmpty()) {
            throw mismatch();
        }
        // Both release paths use the same versioned core. Git adds a separately indexed job binding.
        boolean git = row.get("git_job_id") != null;
        if (git != p.has("repositoryId") || (git && !row.get("git_job_id").equals(p.path("jobId").textValue()))) {
            throw mismatch();
        }
        for (String key : RELEASE_FIELDS) {
            JsonNode field = p.path(key);
            if (key.equals("timeoutSec") || key.equals("maxRetries")) {
                if (!field.isIntegralNumber() || !field.canConvertToInt()) throw mismatch();
            }
            else if (!field.isTextual()) throw mismatch();
        }
        if (p.get("jobId").textValue().isBlank() || p.get("servicePrincipalId").textValue().isBlank()
                || !p.path("servicePrincipalClientId").isTextual() || p.get("servicePrincipalClientId").textValue().isBlank()) {
            throw mismatch();
        }
        for (JsonNode task : p.get("tasks")) {
            if (!task.isObject() || !task.path("sql").isTextual() || task.get("sql").textValue().isBlank()) throw mismatch();
            for (String key : NODE_METADATA) {
                if (key.equals("readOnly") ? !task.path(key).isBoolean() : !task.path(key).isTextual()) throw mismatch();
            }
        }
        try {
            return new Snapshot(p, JobGraph.parse(p.get("tasks")));
        }
        catch (WorkspaceApiException e) {
            throw mismatch();
        }
    }

    private static WorkspaceApiException mismatch()
    {
        return new WorkspaceApiException(409, "PAYLOAD_MISMATCH", "ETL 送审版本校验失败，无法核对任务内容");
    }
}
