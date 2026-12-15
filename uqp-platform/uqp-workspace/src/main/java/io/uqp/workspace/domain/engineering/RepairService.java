package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore.TimelineBinding;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Only Workspace may compute the closure. Confirmation repeats the live inspection before taking the job lock. */
record RepairService(EngineeringStore store, EngineeringService engineering, EtlRunnerRoutes runner)
{
    private record Plan(TimelineBinding binding, List<String> selected, List<String> effective, List<String> inherited,
            String evidence, String digest, String reason, Map<String, Object> impact)
    {
        Map<String, Object> response()
        {
            var response = new LinkedHashMap<>(impact);
            response.put("inheritedKeys", inherited);
            response.put("canSubmit", reason.isEmpty());
            response.put("reason", reason);
            response.put("previewSha256", digest);
            return response;
        }
    }

    Map<String, Object> preview(AuthenticatedUser user, String runId, JsonNode body)
    {
        return inspect(user, runId, body).response();
    }

    @SuppressWarnings("unchecked")
    private Plan inspect(AuthenticatedUser user, String runId, JsonNode body)
    {
        var binding = store.repairBinding(user, runId);
        if (!binding.taskKeys().containsAll(RepairImpact.validateBody(body))) {
            throw WorkspaceApiException.badRequest("INVALID_REPAIR_SELECTION", "请选择当前发布版本中的失败节点");
        }
        var tasks = engineering.failedTasks(binding);
        if (!binding.equals(store.repairBinding(user, runId))) throw stale();
        var impact = RepairImpact.preview(binding.dependencies(), tasks, body);
        var selected = (List<String>) impact.get("selectedKeys");
        var effective = (List<String>) impact.get("effectiveKeys");
        var blockers = (List<String>) impact.get("blockers");
        var inherited = RepairImpact.inherited(binding.dependencies(), effective).stream()
                .filter(key -> !blockers.contains(key)).toList();
        String reason = "";
        String evidence = "";
        if (!blockers.isEmpty()) reason = "仍有未成功的依赖节点，请先解决阻塞或一并选择失败的上游";
        else if (!binding.repairEnabled()) reason = "当前发布版本不支持局部执行，请重新提交 Git 审核并等待合并生效";
        else if (runner == null || !runner.configured(user.tenant(), binding.clientId())) reason = "尚未配置该租户执行器的回调凭据";
        else {
            try {
                evidence = RepairEvidence.digest(user.tenant(), binding.jobId(), runId, binding.approvalId(),
                        binding.payloadSha256(), binding.clientId(), binding.businessDate(), inherited);
            }
            catch (WorkspaceApiException unavailable) {
                reason = "暂时无法核实上游输入和产物是否可复用，请检查执行器提供的证明";
            }
        }
        String digest = reason.isEmpty() ? RepairStore.requestHash(user.tenant(), user.account(), binding.jobId(),
                runId, binding.approvalId(), binding.payloadSha256(), binding.businessDate(), selected, effective, inherited, evidence) : "";
        return new Plan(binding, selected, effective, inherited, evidence, digest, reason, impact);
    }

    Map<String, Object> confirm(AuthenticatedUser user, String ip, String runId, JsonNode body)
    {
        if (body == null || !body.isObject() || body.size() != 4
                || !body.path("previewSha256").asText("").matches("[0-9a-f]{64}")
                || !body.path("requestKey").asText("").matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw invalid();
        }
        UUID request = UUID.fromString(body.get("requestKey").textValue());
        var selected = keys(body.path("selectedKeys"));
        var effective = keys(body.path("effectiveKeys"));
        var previous = store.repairs().replay(user, runId, request, selected, effective, body.get("previewSha256").textValue());
        if (previous != null) return previous;
        var selection = WorkspaceJson.MAPPER.createObjectNode();
        selection.set("selectedKeys", body.get("selectedKeys"));
        Plan plan = inspect(user, runId, selection);
        if (!plan.reason.isEmpty()) throw new WorkspaceApiException(409, "REPAIR_NOT_READY", plan.reason);
        if (!plan.digest.equals(body.get("previewSha256").textValue()) || !selected.equals(plan.selected)
                || !effective.equals(plan.effective)) throw stale();
        return store.repairs().enqueue(user, ip, runId, plan.binding, request, selected, effective, plan.inherited, plan.evidence);
    }

    private static List<String> keys(JsonNode nodes)
    {
        if (!nodes.isArray() || nodes.isEmpty()) throw invalid();
        var keys = nodes.valueStream().map(JsonNode::textValue).toList();
        if (!keys.stream().allMatch(JobGraph::validKey) || new HashSet<>(keys).size() != keys.size()) throw invalid();
        return keys;
    }

    private static WorkspaceApiException invalid()
    {
        return WorkspaceApiException.badRequest("INVALID_REPAIR_REQUEST", "请使用预览中的节点范围、摘要和有效的请求标识");
    }

    private static WorkspaceApiException stale()
    {
        return new WorkspaceApiException(409, "REPAIR_PREVIEW_CHANGED", "发布版本、节点范围或上游证明已变化，请重新预览");
    }
}
