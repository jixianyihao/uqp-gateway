package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.str;

/** The approval ledger stores the exact plan checked at submission. Only the server may read its SQL. */
public record EtlRelease(String approvalId, String payloadSha256, String clientId, List<Map<String, Object>> tasks,
        String dagId, String bundle, String timezone)
{
    public static final String VERSION = "uqp.etl.v1";

    public static String gitDagId(String tenant, String job)
    {
        return "uqp_" + ApprovalStore.sha256Hex(tenant + "/" + job).substring(0, 32);
    }

    public static String definitionHash(Map<String, Object> job)
    {
        Map<String, Object> definition = new LinkedHashMap<>();
        for (String field : List.of("tenantId", "id", "projectId", "scheduleCron", "timezone", "timeoutSec", "maxRetries", "tasks")) {
            definition.put(field, job.get(field));
        }
        return ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(definition));
    }

    static Map<String, Object> snapshot(Map<String, Object> job, Map<String, Object> principal,
            String dagId, List<Map<String, Object>> resolved)
    {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("version", VERSION);
        snapshot.put("tenant", job.get("tenantId"));
        snapshot.put("jobId", job.get("id"));
        snapshot.put("projectId", job.get("projectId"));
        snapshot.put("scheduleCron", job.get("scheduleCron"));
        snapshot.put("timezone", job.get("timezone"));
        snapshot.put("timeoutSec", job.get("timeoutSec"));
        snapshot.put("maxRetries", job.get("maxRetries"));
        snapshot.put("definitionSha256", definitionHash(job));
        snapshot.put("servicePrincipalId", principal.get("id"));
        snapshot.put("servicePrincipalClientId", principal.get("oauthClientId"));
        snapshot.put("dagId", dagId);
        snapshot.put("tasks", resolved);
        return snapshot;
    }

    static EtlRelease verify(String approvalId, String digest, JsonNode payload, Map<String, Object> job,
            Map<String, Object> principal, String dagId)
    {
        if (payload == null || !VERSION.equals(payload.path("version").asText()) ||
                !payload.path("tasks").isArray() || payload.path("tasks").isEmpty()) {
            throw approvalRequired();
        }
        List<Map<String, Object>> tasks = WorkspaceJson.MAPPER.convertValue(payload.get("tasks"), new TypeReference<>() {});
        String clientId = str(principal.get("oauthClientId"));
        String expected = ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(snapshot(job, principal, dagId, tasks)));
        if (clientId.isBlank() || !expected.equals(digest) || tasks.stream().anyMatch(task -> str(task.get("sql")).isBlank())) {
            throw WorkspaceApiException.forbidden("PAYLOAD_MISMATCH", "作业定义、调度目标或服务主体与审批版本不一致，请重新提审");
        }
        return new EtlRelease(approvalId, digest, clientId, tasks, dagId, "", payload.path("timezone").asText());
    }

    public boolean gitManaged()
    {
        return !bundle.isBlank();
    }

    public static WorkspaceApiException approvalRequired()
    {
        return WorkspaceApiException.forbidden("ETL_APPROVAL_REQUIRED", "找不到可验证的 ETL 发布版本，请重新提交审批");
    }
}
