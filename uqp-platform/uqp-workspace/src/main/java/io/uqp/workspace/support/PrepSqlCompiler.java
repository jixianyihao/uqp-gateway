package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.uqp.workspace.support.SqlSafetyGuard.buildQualifiedTable;
import static io.uqp.workspace.support.SqlSafetyGuard.containsForbiddenKeyword;
import static io.uqp.workspace.support.SqlSafetyGuard.requireSafeIdent;

/**
 * Pure stateless SQL compiler for Visual Data Prep transformation pipelines.
 * Compiles ordered low-code steps into safe, read-only CTE SQL with strict identifier & expression validation.
 */
public final class PrepSqlCompiler
{
    private static final Set<String> ALLOWED_AGG_FUNCS = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX", "COUNT_DISTINCT");
    private static final Set<String> ALLOWED_FILTER_OPS = Set.of("=", "!=", ">", ">=", "<", "<=", "CONTAINS", "NOT_NULL", "IS_NULL");

    private PrepSqlCompiler() {}

    public static String compile(
            String sourceEngine,
            String sourceCatalog,
            String sourceSchema,
            String sourceTable,
            JsonNode stepsNode)
    {
        String tableFqn = buildQualifiedTable(sourceEngine, sourceCatalog, sourceSchema, sourceTable);
        List<JsonNode> steps = new ArrayList<>();
        if (stepsNode != null && stepsNode.isArray()) {
            stepsNode.forEach(steps::add);
        }
        if (steps.isEmpty()) {
            return "SELECT *\nFROM " + tableFqn + "\nLIMIT 200";
        }

        StringBuilder cte = new StringBuilder();
        String currentSource = tableFqn;
        int cteIdx = 0;
        boolean hasExplicitLimit = false;

        for (JsonNode step : steps) {
            String type = step.path("type").asText("").trim().toUpperCase(Locale.ROOT);
            String stepSql = switch (type) {
                case "SELECT_COLS" -> compileSelectCols(currentSource, step);
                case "FILTER" -> compileFilter(currentSource, step);
                case "DERIVE" -> compileDerive(currentSource, step);
                case "AGGREGATE" -> compileAggregate(currentSource, step);
                case "SORT" -> compileSort(currentSource, step);
                case "LIMIT" -> {
                    hasExplicitLimit = true;
                    yield compileLimit(currentSource, step);
                }
                default -> throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "不支持的数据准备步骤类型：" + type);
            };
            cteIdx++;
            String cteName = "step_" + cteIdx;
            cte.append(cteIdx == 1 ? "WITH " : ",\n")
                    .append(cteName).append(" AS (\n  ")
                    .append(stepSql.replace("\n", "\n  "))
                    .append("\n)");
            currentSource = cteName;
        }
        cte.append("\nSELECT *\nFROM ").append(currentSource);
        if (!hasExplicitLimit) {
            cte.append("\nLIMIT 200");
        }
        return cte.toString();
    }

    private static String compileSelectCols(String src, JsonNode step)
    {
        JsonNode cols = step.get("columns");
        if (cols == null || !cols.isArray() || cols.isEmpty()) {
            return "SELECT * FROM " + src;
        }
        List<String> valid = new ArrayList<>();
        for (JsonNode c : cols) {
            valid.add(requireSafeIdent(c.asText(""), "字段名"));
        }
        return "SELECT " + String.join(", ", valid) + "\nFROM " + src;
    }

    private static String compileFilter(String src, JsonNode step)
    {
        String col = requireSafeIdent(step.path("column").asText(""), "筛选字段");
        String op = step.path("operator").asText("=").trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_FILTER_OPS.contains(op)) {
            throw WorkspaceApiException.badRequest("INVALID_FILTER_OP", "不支持的筛选运算符：" + op);
        }
        String val = step.path("value").asText("");
        String cond = switch (op) {
            case "IS_NULL" -> col + " IS NULL";
            case "NOT_NULL" -> col + " IS NOT NULL";
            case "CONTAINS" -> "CAST(" + col + " AS VARCHAR) LIKE '%" + val.replace("'", "''") + "%'";
            default -> col + " " + op + " " + formatLiteral(val);
        };
        return "SELECT *\nFROM " + src + "\nWHERE " + cond;
    }

    private static String compileDerive(String src, JsonNode step)
    {
        String alias = requireSafeIdent(step.path("alias").asText(""), "派生列别名");
        String expr = step.path("expression").asText("").trim();
        if (expr.isEmpty() || expr.contains(";") || expr.contains("--") || expr.contains("/*") || containsForbiddenKeyword(expr)) {
            throw WorkspaceApiException.badRequest("INVALID_DERIVE_EXPR", "派生列表达式为空或包含非法 SQL 关键字");
        }
        return "SELECT *, (" + expr + ") AS " + alias + "\nFROM " + src;
    }

    private static String compileAggregate(String src, JsonNode step)
    {
        List<String> groupCols = new ArrayList<>();
        JsonNode gb = step.get("groupBy");
        if (gb != null && gb.isArray()) {
            for (JsonNode g : gb) {
                String c = g.asText("").trim();
                if (!c.isEmpty()) {
                    groupCols.add(requireSafeIdent(c, "分组字段"));
                }
            }
        }
        List<String> selectItems = new ArrayList<>(groupCols);
        JsonNode metrics = step.get("metrics");
        if (metrics != null && metrics.isArray() && !metrics.isEmpty()) {
            for (JsonNode m : metrics) {
                String func = m.path("func").asText("COUNT").trim().toUpperCase(Locale.ROOT);
                if (!ALLOWED_AGG_FUNCS.contains(func)) {
                    throw WorkspaceApiException.badRequest("INVALID_AGG_FUNC", "不支持的聚合函数：" + func);
                }
                String col = m.path("column").asText("*").trim();
                String expr;
                if ("*".equals(col) && "COUNT".equals(func)) {
                    expr = "COUNT(*)";
                }
                else if ("COUNT_DISTINCT".equals(func)) {
                    expr = "COUNT(DISTINCT " + requireSafeIdent(col, "聚合字段") + ")";
                }
                else {
                    expr = func + "(" + requireSafeIdent(col, "聚合字段") + ")";
                }
                String alias = requireSafeIdent(m.path("alias").asText(func.toLowerCase(Locale.ROOT) + "_val"), "指标别名");
                selectItems.add(expr + " AS " + alias);
            }
        }
        else {
            selectItems.add("COUNT(*) AS row_count");
        }
        String sql = "SELECT " + String.join(", ", selectItems) + "\nFROM " + src;
        if (!groupCols.isEmpty()) {
            sql += "\nGROUP BY " + String.join(", ", groupCols);
        }
        return sql;
    }

    private static String compileSort(String src, JsonNode step)
    {
        String col = requireSafeIdent(step.path("column").asText(""), "排序字段");
        String dir = "ASC".equalsIgnoreCase(step.path("direction").asText("DESC")) ? "ASC" : "DESC";
        return "SELECT *\nFROM " + src + "\nORDER BY " + col + " " + dir;
    }

    private static String compileLimit(String src, JsonNode step)
    {
        int lim = Math.max(1, Math.min(10000, step.path("limit").asInt(100)));
        return "SELECT *\nFROM " + src + "\nLIMIT " + lim;
    }

    private static String formatLiteral(String val)
    {
        if (val == null) {
            return "''";
        }
        String t = val.trim();
        if (t.matches("^-?\\d+(\\.\\d+)?$")) {
            return t;
        }
        return "'" + t.replace("'", "''") + "'";
    }
}
