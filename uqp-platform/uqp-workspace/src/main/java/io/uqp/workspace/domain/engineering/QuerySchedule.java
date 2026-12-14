package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.GitDagFile;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.requireVersionTime;

/** Only the trigger is editable here. Task definitions belong to the saved query and the job editor. */
record QuerySchedule(String name, String cron, String timezone, boolean enabled, Instant expected)
{
    static boolean matches(Map<String, Object> job)
    {
        if (!(job.get("scheduleCron") instanceof String cron) || cron.isBlank()
                || !(job.get("tasks") instanceof JsonNode tasks) || !tasks.isArray() || tasks.size() != 1
                || tasks.get(0).path("queryId").asText("").isBlank() || !(job.get("tags") instanceof JsonNode tags)) {
            return false;
        }
        for (JsonNode tag : tags) {
            if ("SQL调度".equals(tag.textValue())) return true;
        }
        return false;
    }

    static QuerySchedule parse(JsonNode body, boolean create)
    {
        String version = create ? "expectedQueryUpdatedAt" : "expectedUpdatedAt";
        var fields = Set.of("name", "scheduleCron", "timezone", "enabled", version);
        if (!body.isObject() || body.size() != fields.size() || !body.path("enabled").isBoolean()
                || fields.stream().anyMatch(key -> !key.equals("enabled") && !body.path(key).isTextual())) {
            throw invalid("仅接受计划名称、Cron、时区、启用标记和版本时间");
        }
        String name = body.get("name").textValue().strip();
        String cron = body.get("scheduleCron").textValue().strip();
        String timezone = body.get("timezone").textValue().strip();
        boolean enabled = body.get("enabled").booleanValue();
        if (name.isEmpty() || name.length() > 200 || name.indexOf(0) >= 0 || cron.length() > 64 || timezone.length() > 64) {
            throw invalid("计划名称为 1 到 200 个字符，Cron 和时区各不超过 64 个字符");
        }
        if (cron.isEmpty() && (create || enabled)) {
            throw invalid("仅移除已存在的调度时可同时清空 Cron 并停用计划");
        }
        GitDagFile.validateSchedule(cron, timezone);
        return new QuerySchedule(name, cron, timezone, enabled, requireVersionTime(body.get(version)));
    }

    void requireCurrent(Instant current)
    {
        if (!expected.equals(current)) {
            throw new WorkspaceApiException(409, "SCHEDULE_CHANGED", "查询或调度计划已更新，请刷新后重试");
        }
    }

    JsonNode jobDefinition(String queryId, String queryName)
    {
        var job = WorkspaceJson.MAPPER.createObjectNode();
        job.put("name", name).put("scheduleCron", cron).put("timezone", timezone).put("enabled", enabled);
        job.putArray("tags").add("SQL调度");
        // JobTaskPreflight reads SQL and connection settings under the acting user's current ACL.
        // The approved release subsequently pins the checked snapshot for the tenant.
        job.putArray("tasks").addObject().put("name", queryName).put("queryId", queryId).put("readOnly", true);
        return job;
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_QUERY_SCHEDULE", message);
    }
}
