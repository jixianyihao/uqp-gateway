package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** A quality rule is a closed comparison, never a free-form SQL predicate. */
record PrepQuality(String ruleKey, String action, String predicate)
{
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");
    private static final Pattern DECIMAL = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");
    private static final Set<String> ACTIONS = Set.of("KEEP", "DROP", "FAIL");
    private static final Set<String> OPERATORS = Set.of("<=", "<", "=", "!=", ">", ">=", "NOT_NULL");
    private static final Set<String> FIELDS = Set.of("id", "type", "ruleKey", "action", "column", "op", "otherColumn", "value");

    static List<PrepQuality> rules(JsonNode steps)
    {
        var rules = new ArrayList<PrepQuality>();
        if (steps == null || !steps.isArray()) return rules;
        var keys = new HashSet<String>();
        for (JsonNode step : steps) {
            if (!"QUALITY".equalsIgnoreCase(step.path("type").asText("").trim())) continue;
            if (rules.size() >= 8) throw invalid("一个流程最多可配置 8 条质量规则");
            for (var field : step.properties()) {
                if (!FIELDS.contains(field.getKey())) throw invalid("质量规则包含不支持的字段");
            }
            String key = step.path("ruleKey").asText("");
            if (!KEY.matcher(key).matches() || !keys.add(key.toLowerCase(Locale.ROOT))) {
                throw invalid("规则标识不可重复，须以英文字母开头，仅含字母、数字和下划线，最多 40 个字符");
            }
            String action = step.path("action").asText("");
            if (!ACTIONS.contains(action)) throw invalid("质量规则仅支持 KEEP、DROP 或 FAIL");
            rules.add(new PrepQuality(key, action, comparison(step)));
        }
        return List.copyOf(rules);
    }

    private static String comparison(JsonNode step)
    {
        String column = PrepSqlCompiler.qualityColumn(step.path("column").asText(""));
        String op = step.path("op").asText("");
        if (!OPERATORS.contains(op)) throw invalid("不支持的质量规则比较符");
        if ("NOT_NULL".equals(op)) {
            if (step.has("value") || step.has("otherColumn")) throw invalid("非空检查不接受比较值");
            return column + " IS NOT NULL";
        }
        if (step.has("value") == step.has("otherColumn")) throw invalid("请选择一个比较字段或填写一个数值");
        String right = step.has("otherColumn") ? PrepSqlCompiler.qualityColumn(step.get("otherColumn").asText(""))
                : decimal(step.get("value").textValue());
        return column + " " + op + " " + right;
    }

    private static String decimal(String value)
    {
        if (value == null || value.length() > 40 || !DECIMAL.matcher(value).matches()) {
            throw invalid("比较值须为十进制数字字符串");
        }
        int digits = value.length() - (value.startsWith("-") ? 1 : 0) - (value.contains(".") ? 1 : 0);
        if (digits > 38) throw invalid("比较值最多支持 38 位数字");
        // A bare integer literal may overflow BIGINT before the engine infers a decimal type.
        return digits > 18 && !value.contains(".") ? "CAST('" + value + "' AS DECIMAL(38, 0))" : value;
    }

    String aggregate(String source, String engine)
    {
        if (!engine.equals("TRINO") && !engine.equals("SPARK")) throw invalid("质量规则仅支持 Trino 和 Spark 数据源");
        // CASE falls through on both FALSE and UNKNOWN. COUNT returns zero on an empty input.
        String failed = "COUNT(CASE WHEN (" + predicate + ") THEN NULL ELSE 1 END)";
        String counts = "SELECT COUNT(*) AS checked_rows, " + failed + " AS failed_rows\nFROM " + source;
        if (!action.equals("FAIL")) return counts;
        // The error controls row existence, so a consumer that only counts rows cannot prune it
        // as an unused projection. Depend on the actual count to avoid planning-time failures.
        String textType = engine.equals("SPARK") ? "STRING" : "VARCHAR";
        String message = "CONCAT('UQP_QUALITY_" + ruleKey + "_', CAST(" + failed + " AS " + textType + "))";
        if (engine.equals("SPARK")) {
            return counts + "\nHAVING IF(" + failed + " = 0, TRUE, raise_error(" + message + "))";
        }
        return counts + "\nHAVING CAST(CASE WHEN " + failed + " = 0 THEN '0' ELSE " + message + " END AS BIGINT) = 0";
    }

    /** Rebuild the exact compiler output before removing the FAIL gate for a count-only observation. */
    static String countSql(String sql, String source, String engine, String key, String policy)
    {
        String marker = "SELECT COUNT(*) AS checked_rows, COUNT(CASE WHEN (";
        int start = sql.lastIndexOf(marker);
        int stop = sql.indexOf(") THEN NULL ELSE 1 END) AS failed_rows\nFROM ", start);
        if (start < 0 || stop <= start + marker.length() || !KEY.matcher(key).matches() || !ACTIONS.contains(policy)) {
            throw invalid("缺少有效的质量计数表达式");
        }
        String[] parts = sql.substring(start + marker.length(), stop).split(" ", 3);
        if (parts.length != 3) throw invalid("无法核实质量比较条件");
        var step = WorkspaceJson.MAPPER.createObjectNode().put("column", parts[0]).put("op", parts[1]);
        if (parts[1].equals("IS") && parts[2].equals("NOT NULL")) step.put("op", "NOT_NULL");
        else if (parts[2].startsWith("CAST('") && parts[2].indexOf("' AS DECIMAL(") > 6) {
            step.put("value", parts[2].substring(6, parts[2].indexOf("' AS DECIMAL(")));
        }
        else step.put(DECIMAL.matcher(parts[2]).matches() ? "value" : "otherColumn", parts[2]);
        var rule = new PrepQuality(key, policy, comparison(step));
        String prefix = sql.substring(0, start);
        if (!sql.equals(prefix + rule.aggregate(source, engine))) throw invalid("质量计数与已发布规则不匹配");
        return prefix + new PrepQuality(key, "KEEP", rule.predicate()).aggregate(source, engine);
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_PREP_QUALITY", message);
    }
}
