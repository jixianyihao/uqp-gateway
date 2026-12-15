package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.support.PrepSqlCompiler;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.str;

/** Only a complete, freshly compiled saved recipe can give an inline task a quality identity. */
public final class QualityBinding
{
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");
    private static final Set<String> POLICIES = Set.of("KEEP", "DROP", "FAIL");

    private QualityBinding() {}

    private static boolean rule(JsonNode value)
    {
        return value.isObject() && value.size() == 3 && value.path("ruleKey").isTextual()
                && KEY.matcher(value.get("ruleKey").textValue()).matches()
                && POLICIES.contains(value.path("policy").asText(""));
    }

    private static boolean inline(JsonNode task)
    {
        return task.path("readOnly").isBoolean() && task.get("readOnly").booleanValue()
                && !task.has("businessDateOffsetDays") && (!task.has("queryId") || "".equals(task.get("queryId").textValue()))
                && task.path("sql").isTextual() && !task.get("sql").textValue().isBlank()
                && task.path("cid").isTextual() && !task.get("cid").textValue().isBlank()
                && task.path("catalog").isTextual() && task.path("schema").isTextual()
                && Set.of("TRINO", "SPARK").contains(task.path("engine").asText(""));
    }

    /** Old tasks named quality_* predate bindings and must not become trusted merely by name. */
    static String validateDraft(JsonNode tasks)
    {
        if (tasks.valueStream().anyMatch(t -> t.has("quality"))) throw invalid();
        if (tasks.valueStream().noneMatch(t -> t.has("qualitySource"))) return null;
        String id = tasks.path(0).path("qualitySource").path("flowId").asText("");
        if (tasks.size() < 2 || tasks.size() > 9 || !id.matches("[a-zA-Z0-9_-]{1,64}")) throw invalid();
        for (int i = 0; i < tasks.size(); i++) {
            JsonNode task = tasks.get(i);
            JsonNode parents = task.path("dependsOn");
            if (!inline(task) || !parents.isArray() || parents.size() != (i == 0 ? 0 : 1)
                    || (i > 0 && !parents.get(0).equals(tasks.get(i - 1).get("taskKey")))) throw invalid();
            if (i == tasks.size() - 1) {
                if (task.has("qualitySource") || !"prepared_result".equals(task.path("taskKey").textValue())) throw invalid();
            }
            else {
                var source = task.path("qualitySource");
                if (!rule(source) || !id.equals(source.path("flowId").textValue())
                        || !("quality_" + source.get("ruleKey").textValue()).equals(task.path("taskKey").textValue())) throw invalid();
            }
        }
        return id;
    }

    static void verifyDraft(EngineeringStore store, AuthenticatedUser user, JsonNode tasks)
    {
        String id = validateDraft(tasks);
        if (id == null) return;
        if (store == null) throw invalid();
        var flow = store.requirePrepFlow(user, id, "VIEWER");
        var plan = PrepSqlCompiler.plan(WorkspaceJson.MAPPER.valueToTree(flow), PrepSqlCompiler.Purpose.JOB);
        if (tasks.size() != plan.qualityChecks().size() + 1) throw changed();
        for (int i = 0; i < tasks.size(); i++) {
            JsonNode task = tasks.get(i);
            if (!str(flow.get("sourceCid")).trim().equals(task.get("cid").textValue())
                    || !str(flow.get("sourceEngine")).trim().toUpperCase(Locale.ROOT).equals(task.get("engine").textValue())
                    || !str(flow.get("sourceCatalog")).trim().equals(task.get("catalog").textValue())
                    || !str(flow.get("sourceSchema")).trim().equals(task.get("schema").textValue())) throw changed();
            if (i == tasks.size() - 1) {
                if (!plan.sql().equals(task.get("sql").textValue())) throw changed();
            }
            else {
                var check = plan.qualityChecks().get(i);
                var source = task.get("qualitySource");
                if (!check.get("ruleKey").equals(source.get("ruleKey").textValue())
                        || !check.get("action").equals(source.get("policy").textValue())
                        || !check.get("sql").equals(task.get("sql").textValue())) throw changed();
            }
        }
    }

    /** This projection also lets approval review compare a draft without reloading the mutable flow. */
    static Map<String, String> projection(JsonNode source, Map<String, Object> resolved)
    {
        if (!rule(source)) throw invalid();
        String key = source.get("ruleKey").textValue();
        String policy = source.get("policy").textValue();
        return Map.of("ruleKey", key, "policy", policy, "ruleSha256", digest(WorkspaceJson.MAPPER.valueToTree(resolved), key, policy));
    }

    /** A stable identity across display renames, never an authorization token. */
    public static String digest(JsonNode resolvedTask, String ruleKey, String policy)
    {
        return ApprovalStore.sha256Hex(WorkspaceJson.write(List.of(ruleKey, policy, resolvedTask.path("taskKey"),
                resolvedTask.path("engine"), resolvedTask.path("cid"), resolvedTask.path("catalog"),
                resolvedTask.path("schema"), resolvedTask.path("readOnly"), resolvedTask.path("sql"))));
    }

    public static boolean valid(JsonNode resolvedTask)
    {
        if (resolvedTask == null || !inline(resolvedTask) || resolvedTask.has("qualitySource")) return false;
        var quality = resolvedTask.path("quality");
        if (!rule(quality)) return false;
        String key = quality.get("ruleKey").textValue();
        return ("quality_" + key).equals(resolvedTask.path("taskKey").textValue())
                && digest(resolvedTask, key, quality.get("policy").textValue()).equals(quality.path("ruleSha256").textValue());
    }

    /** Only for tasks from a verified approval, never for SQL supplied to an observation request. */
    public static String countSql(JsonNode resolvedTask)
    {
        if (!valid(resolvedTask)) throw invalid();
        JsonNode quality = resolvedTask.get("quality");
        return PrepSqlCompiler.qualityCountSql(resolvedTask.get("sql").textValue(), resolvedTask.get("engine").textValue(),
                resolvedTask.get("catalog").textValue(), resolvedTask.get("schema").textValue(),
                quality.get("ruleKey").textValue(), quality.get("policy").textValue());
    }

    private static WorkspaceApiException invalid()
    {
        return WorkspaceApiException.badRequest("INVALID_QUALITY_BINDING", "质量任务须使用数据准备生成的完整只读任务链");
    }

    private static WorkspaceApiException changed()
    {
        return new WorkspaceApiException(409, "QUALITY_SOURCE_CHANGED", "质量规则、数据源或作业 SQL 已变化，请从已保存的数据准备流程重新生成作业");
    }
}
