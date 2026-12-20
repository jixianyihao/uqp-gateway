package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobParameters;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.str;

/** The approval ledger stores the exact plan checked at submission. Only the server may read its SQL. */
public record EtlRelease(String approvalId, String payloadSha256, String clientId, List<Map<String, Object>> tasks,
        String dagId, String bundle, String timezone, int maxConcurrentRuns, Map<String, String> parameters,
        JobAssets.Spec assets)
{
    public static final String VERSION = "uqp.etl.v1";

    public EtlRelease(String approvalId, String payloadSha256, String clientId, List<Map<String, Object>> tasks,
            String dagId, String bundle, String timezone)
    {
        this(approvalId, payloadSha256, clientId, tasks, dagId, bundle, timezone, 1, Map.of(), JobAssets.Spec.EMPTY);
    }

    public EtlRelease(String approvalId, String payloadSha256, String clientId, List<Map<String, Object>> tasks,
            String dagId, String bundle, String timezone, int maxConcurrentRuns, Map<String, String> parameters)
    {
        this(approvalId, payloadSha256, clientId, tasks, dagId, bundle, timezone, maxConcurrentRuns, parameters, JobAssets.Spec.EMPTY);
    }

    public static String gitDagId(String tenant, String job)
    {
        return "uqp_" + ApprovalStore.sha256Hex(tenant + "/" + job).substring(0, 32);
    }

    public static int maxConcurrentRuns(Map<String, Object> job)
    {
        Object raw = job == null ? null : job.get("maxConcurrentRuns");
        if (raw instanceof Number n) {
            return Math.max(1, Math.min(20, n.intValue()));
        }
        return 1;
    }

    public static String definitionHash(Map<String, Object> job)
    {
        Map<String, Object> definition = new LinkedHashMap<>();
        for (String field : List.of("tenantId", "id", "projectId", "scheduleCron", "timezone", "timeoutSec", "maxRetries", "tasks")) {
            definition.put(field, job.get(field));
        }
        // Only freeze concurrency / parameters / assets when explicitly configured so historical approvals stay byte-compatible.
        int maxConc = maxConcurrentRuns(job);
        if (maxConc != 1) {
            definition.put("maxConcurrentRuns", maxConc);
        }
        Map<String, String> params = JobParameters.fromMap(job.get("parameters"));
        if (!params.isEmpty()) {
            definition.put("parameters", params);
        }
        JobAssets.Spec assetSpec = JobAssets.fromObject(job.get("triggerConfig"));
        if (assetSpec.hasAssets()) {
            definition.put("triggerConfig", assetSpec.toMap());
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
        int maxConc = maxConcurrentRuns(job);
        if (maxConc != 1) {
            snapshot.put("maxConcurrentRuns", maxConc);
        }
        Map<String, String> params = JobParameters.fromMap(job.get("parameters"));
        if (!params.isEmpty()) {
            snapshot.put("parameters", params);
        }
        JobAssets.Spec assetSpec = JobAssets.fromObject(job.get("triggerConfig"));
        if (assetSpec.hasAssets()) {
            JobAssets.validateWithSchedule(assetSpec, str(job.get("scheduleCron")));
            snapshot.put("triggerConfig", assetSpec.toMap());
        }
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
        int maxConc = payload.has("maxConcurrentRuns") ? Math.max(1, Math.min(20, payload.path("maxConcurrentRuns").asInt(1))) : 1;
        Map<String, String> params = payload.has("parameters") ? JobParameters.normalize(payload.get("parameters")) : Map.of();
        JobAssets.Spec assets = payload.has("triggerConfig") ? JobAssets.parse(payload.get("triggerConfig")) : JobAssets.Spec.EMPTY;
        return new EtlRelease(approvalId, digest, clientId, tasks, dagId, "", payload.path("timezone").asText(), maxConc, params, assets);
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
