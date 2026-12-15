package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.Map;

/** Verify the aggregate contract. Missing or truncated counts never stand for zero. */
final class PrepQualityResult
{
    private PrepQualityResult() {}

    static Map<String, String> read(String key, String action, Map<String, Object> view)
    {
        if (!"SUCCEEDED".equals(view.get("status"))) throw blocked(key);
        JsonNode columns = WorkspaceJson.MAPPER.valueToTree(view.get("columns"));
        JsonNode rows = WorkspaceJson.MAPPER.valueToTree(view.get("rows"));
        if (!columns.isArray() || columns.size() != 2
                || !"checked_rows".equals(columns.get(0).path("name").textValue())
                || !"failed_rows".equals(columns.get(1).path("name").textValue())
                || !rows.isArray() || rows.size() != 1 || !rows.get(0).isArray() || rows.get(0).size() != 2
                || !Boolean.FALSE.equals(view.get("truncated"))
                || !(view.get("rowCount") instanceof Number n) || n.longValue() != 1) throw invalid(key);
        long checked = count(rows.get(0).get(0), key);
        long failed = count(rows.get(0).get(1), key);
        if (failed > checked) throw invalid(key);
        if (failed != 0 && "FAIL".equals(action)) throw blocked(key);
        return Map.of("ruleKey", key, "action", action, "checkedRows", Long.toString(checked), "failedRows", Long.toString(failed));
    }

    private static long count(JsonNode value, String key)
    {
        if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0) return value.longValue();
        if (value.isTextual() && value.asText().matches("0|[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(value.asText());
            }
            catch (NumberFormatException overflow) {
                throw invalid(key);
            }
        }
        throw invalid(key);
    }

    static WorkspaceApiException blocked(String key)
    {
        return new WorkspaceApiException(422, "PREP_QUALITY_FAILED", "质量检查 " + key + " 未通过或执行失败，后续步骤未执行");
    }

    private static WorkspaceApiException invalid(String key)
    {
        return new WorkspaceApiException(422, "PREP_QUALITY_INVALID", "质量检查 " + key + " 未返回完整的异常统计，已停止预览");
    }
}
