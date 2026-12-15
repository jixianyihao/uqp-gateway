package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only impact of a selection on one published all-success DAG. A success is not proof of reusable output. */
final class RepairImpact
{
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "SKIPPED");

    private RepairImpact() {}

    static Map<String, Object> preview(Map<String, List<String>> dependencies, List<Map<String, Object>> tasks, JsonNode body)
    {
        Set<String> selected = validateBody(body);
        if (dependencies == null || dependencies.isEmpty() || tasks == null || tasks.size() != dependencies.size()) {
            throw incomplete();
        }
        Map<String, String> states = new HashMap<>();
        for (var task : tasks) {
            if (task == null || !(task.get("taskKey") instanceof String key) || !JobGraph.validKey(key)
                    || !dependencies.containsKey(key) || !(task.get("status") instanceof String status)
                    || !TERMINAL.contains(status) || states.putIfAbsent(key, status) != null) {
                throw incomplete();
            }
        }
        if (selected.stream().anyMatch(key -> !"FAILED".equals(states.get(key)))) throw invalidSelection();

        // The release provides topological order. One forward pass reaches every downstream branch,
        // including joins where only one of several parents is affected.
        Set<String> effective = new HashSet<>(selected);
        Set<String> visited = new HashSet<>();
        for (var node : dependencies.entrySet()) {
            String key = node.getKey();
            if (!JobGraph.validKey(key) || node.getValue() == null) throw incomplete();
            Set<String> parents = new HashSet<>();
            for (String parent : node.getValue()) {
                if (!visited.contains(parent) || !parents.add(parent)) throw incomplete();
                if ("SUCCEEDED".equals(states.get(key)) && !"SUCCEEDED".equals(states.get(parent))) {
                    throw new WorkspaceApiException(409, "REPAIR_STATE_CONFLICT",
                            "存在上游未成功、下游已成功的记录，请先核对调度器中的节点状态");
                }
                if (effective.contains(parent)) effective.add(key);
            }
            visited.add(key);
        }

        // Walk backwards only from the affected subgraph. A failed sibling of an ancestor is unrelated.
        List<String> order = List.copyOf(dependencies.keySet());
        List<String> required = inherited(dependencies, List.copyOf(effective));
        List<String> outside = order.stream().filter(key -> !effective.contains(key)).toList();
        return Map.of(
                "selectedKeys", order.stream().filter(selected::contains).toList(),
                "effectiveKeys", order.stream().filter(effective::contains).toList(),
                "blockers", outside.stream().filter(key -> required.contains(key) && !"SUCCEEDED".equals(states.get(key))).toList(),
                "outsideKeys", outside);
    }

    static List<String> inherited(Map<String, List<String>> dependencies, List<String> effectiveKeys)
    {
        Set<String> required = new HashSet<>(effectiveKeys);
        List<String> order = List.copyOf(dependencies.keySet());
        for (String key : order.reversed()) {
            if (required.contains(key)) required.addAll(dependencies.get(key));
        }
        required.removeAll(effectiveKeys);
        return order.stream().filter(required::contains).toList();
    }

    static Set<String> validateBody(JsonNode body)
    {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("selectedKeys").isArray()
                || body.get("selectedKeys").isEmpty()) throw invalidSelection();
        Set<String> keys = new HashSet<>();
        for (JsonNode value : body.get("selectedKeys")) {
            String key = value.textValue();
            if (!JobGraph.validKey(key) || !keys.add(key)) throw invalidSelection();
        }
        return Set.copyOf(keys);
    }

    private static WorkspaceApiException invalidSelection()
    {
        return WorkspaceApiException.badRequest("INVALID_REPAIR_SELECTION", "请仅选择本次运行中明确失败的节点，每个节点只能选择一次");
    }

    private static WorkspaceApiException incomplete()
    {
        return new WorkspaceApiException(409, "REPAIR_EVIDENCE_INCOMPLETE", "缺少完整的发布依赖或节点终态，暂时无法预览影响范围");
    }
}
