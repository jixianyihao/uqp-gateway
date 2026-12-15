package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.FunctionCall;
import io.trino.sql.tree.Identifier;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.Parameter;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.QuerySpecification;
import io.trino.sql.tree.Table;
import io.uqp.workspace.WorkspaceApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.SqlSafetyGuard.buildQualifiedTable;
import static io.uqp.workspace.support.SqlSafetyGuard.containsForbiddenKeyword;

/**
 * Pure stateless SQL compiler for Visual Data Prep transformation pipelines.
 * Compiles ordered low-code steps into safe, read-only CTE SQL with strict identifier & expression validation.
 */
public final class PrepSqlCompiler
{
    public enum Purpose { PREVIEW, JOB }

    public record Plan(String sql, List<Map<String, Object>> qualityChecks) {}

    public static final int PREVIEW_ROWS = 200;
    private static final SqlParser PARSER = new SqlParser();
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of("reflect", "try_reflect", "java_method", "identifier");
    private static final Set<String> ALLOWED_AGG_FUNCS = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX", "COUNT_DISTINCT");
    private static final Set<String> ALLOWED_FILTER_OPS = Set.of("=", "!=", ">", ">=", "<", "<=", "CONTAINS", "NOT_NULL", "IS_NULL");

    private PrepSqlCompiler() {}

    public static Purpose purpose(JsonNode body)
    {
        if (!body.has("purpose")) return Purpose.PREVIEW;
        return switch (body.get("purpose").asText("")) {
            case "PREVIEW" -> Purpose.PREVIEW;
            case "JOB" -> Purpose.JOB;
            default -> throw WorkspaceApiException.badRequest("INVALID_PREP_PURPOSE", "编译用途仅支持 PREVIEW 或 JOB");
        };
    }

    public static String compile(JsonNode body, Purpose purpose)
    {
        return plan(body, purpose).sql();
    }

    public static List<Map<String, Object>> qualityChecks(JsonNode body)
    {
        return plan(body, purpose(body)).qualityChecks();
    }

    public static void validateQuality(JsonNode steps)
    {
        PrepQuality.rules(steps);
    }

    /** Only for a frozen, verified release. The mutable flow is never consulted during observation. */
    public static String qualityCountSql(String sql, String engine, String catalog, String schema, String key, String policy)
    {
        try {
            if (PARSER.createStatement(sql) instanceof Query query) {
                String previous = null;
                if (query.getWith().isPresent()) {
                    var with = query.getWith().get();
                    if (with.isRecursive() || !sql.startsWith("WITH step_1 AS (\n  SELECT ")) throw invalidCount();
                    int index = 0;
                    for (var step : with.getQueries()) {
                        String name = "step_" + ++index;
                        if (!name.equals(step.getName().getValue()) || step.getQuery().getWith().isPresent()) throw invalidCount();
                        checkCountSource(step.getQuery(), previous, catalog, schema);
                        previous = name;
                    }
                }
                else if (!sql.startsWith("SELECT COUNT(*)")) throw invalidCount();
                String source = checkCountSource(query, previous, catalog, schema);
                return checkedQuery(PrepQuality.countSql(sql, source, engine, key, policy));
            }
        }
        catch (RuntimeException | StackOverflowError ignored) {
            // Never include parser diagnostics or approved SQL in an observation error.
        }
        throw invalidCount();
    }

    private static String checkCountSource(Query query, String previous, String catalog, String schema)
    {
        if (!(query.getQueryBody() instanceof QuerySpecification select) || !scalar(select)
                || !(select.getFrom().orElse(null) instanceof Table table)) throw invalidCount();
        String source = String.join(".", table.getName().getOriginalParts().stream().map(Identifier::getValue).toList());
        String expected = previous == null
                ? buildQualifiedTable("TRINO", catalog, schema, table.getName().getOriginalParts().getLast().getValue()) : previous;
        if (!expected.equals(source)) throw invalidCount();
        return source;
    }

    private static WorkspaceApiException invalidCount()
    {
        return WorkspaceApiException.badRequest("INVALID_PREP_QUALITY", "无法核实发布版本中的质量计数查询");
    }

    public static Plan plan(JsonNode body, Purpose purpose)
    {
        return plan(body.path("sourceEngine").asText("TRINO"), body.path("sourceCatalog").asText(""),
                body.path("sourceSchema").asText(""), body.path("sourceTable").asText(""), body.get("steps"), purpose);
    }

    public static String compile(
            String sourceEngine,
            String sourceCatalog,
            String sourceSchema,
            String sourceTable,
            JsonNode stepsNode)
    {
        return compile(sourceEngine, sourceCatalog, sourceSchema, sourceTable, stepsNode, Purpose.PREVIEW);
    }

    public static String compile(String sourceEngine, String sourceCatalog, String sourceSchema, String sourceTable,
            JsonNode stepsNode, Purpose purpose)
    {
        return plan(sourceEngine, sourceCatalog, sourceSchema, sourceTable, stepsNode, purpose).sql();
    }

    private static Plan plan(String sourceEngine, String sourceCatalog, String sourceSchema, String sourceTable,
            JsonNode stepsNode, Purpose purpose)
    {
        if (stepsNode != null && !stepsNode.isNull() && !stepsNode.isArray()) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "数据准备步骤必须是数组");
        }
        String engine = sourceEngine == null || sourceEngine.isBlank() ? "TRINO" : sourceEngine.strip().toUpperCase(Locale.ROOT);
        if (purpose == Purpose.JOB && !Set.of("TRINO", "SPARK").contains(engine)) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_SOURCE", "作业仅支持 TRINO 或 SPARK 数据源");
        }
        // Both Trino and Spark jobs need the selected catalog. Never silently switch a Spark job to its default.
        String currentSource = buildQualifiedTable(engine.equals("SPARK") ? "TRINO" : engine, sourceCatalog, sourceSchema, sourceTable);
        if (currentSource.contains("--")) {
            throw WorkspaceApiException.badRequest("INVALID_IDENTIFIER", "数据源名称不能包含 SQL 注释");
        }
        StringBuilder cte = new StringBuilder();
        int cteIdx = 0;
        Sort sort = null;
        var quality = PrepQuality.rules(stepsNode).iterator();
        List<Map<String, Object>> checks = new ArrayList<>();
        List<String> gates = new ArrayList<>();
        for (int i = 0; stepsNode != null && i < stepsNode.size(); i++) {
            JsonNode step = stepsNode.get(i);
            String type = step.path("type").asText("").trim().toUpperCase(Locale.ROOT);
            // Trino can discard an ORDER BY inside a CTE. Apply it at the consuming LIMIT
            // and the final SELECT, while the sort column is still part of the result.
            if (type.equals("SORT")) {
                sort = sortStep(step);
                continue;
            }
            if (type.equals("AGGREGATE") || (sort != null && type.equals("SELECT_COLS") && !sort.retainedBy(step))) {
                sort = null;
            }
            String stepSql;
            if (type.equals("QUALITY")) {
                var rule = quality.next();
                String aggregate = rule.aggregate(currentSource, engine);
                // Each query sees exactly the prefix before its rule. A later LIMIT, DROP or
                // aggregation cannot hide failures. Earlier user-authored steps still apply.
                String check = cte.isEmpty() ? aggregate : cte + "\n" + aggregate;
                checks.add(Map.of("ruleKey", rule.ruleKey(), "action", rule.action(), "sql", checkedQuery(check)));
                if (rule.action().equals("FAIL")) gates.add(aggregate);
                if (!rule.action().equals("DROP")) continue;
                stepSql = "SELECT *\nFROM " + currentSource + "\nWHERE " + rule.predicate();
            }
            else stepSql = switch (type) {
                case "SELECT_COLS" -> compileSelectCols(currentSource, step);
                case "FILTER" -> compileFilter(currentSource, step);
                case "DERIVE" -> compileDerive(currentSource, step);
                case "AGGREGATE" -> compileAggregate(currentSource, step);
                case "LIMIT" -> compileLimit(currentSource, step, sort);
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
        if (!cte.isEmpty()) cte.append('\n');
        if (gates.isEmpty()) {
            cte.append("SELECT *\nFROM ").append(currentSource);
        }
        else {
            // The independent checks run first. Repeat FAIL gates in the data query so its
            // own snapshot is checked too, before applying the outer preview limit.
            cte.append("SELECT prep_rows.*\nFROM ").append(currentSource).append(" AS prep_rows");
            for (int i = 0; i < gates.size(); i++) {
                cte.append("\nCROSS JOIN (\n  ").append(gates.get(i).replace("\n", "\n  "))
                        .append("\n) AS quality_gate_").append(i + 1);
            }
        }
        if (sort != null) cte.append(sort.clause(gates.isEmpty() ? "" : "prep_rows."));
        // A user LIMIT is part of the workflow, even if another transformation follows it.
        // Only previews get an additional cap, always at the outermost level.
        if (purpose != Purpose.JOB) cte.append("\nLIMIT ").append(PREVIEW_ROWS);
        return new Plan(checkedQuery(cte.toString()), List.copyOf(checks));
    }

    private static String checkedQuery(String sql)
    {
        try {
            if (PARSER.createStatement(sql) instanceof Query) return sql;
        }
        catch (RuntimeException | StackOverflowError ignored) {
            // Do not return a parser error containing user data.
        }
        throw WorkspaceApiException.badRequest("INVALID_PREP_SQL", "请检查表名、字段名和表达式，数据准备仅支持单条只读查询");
    }

    static String qualityColumn(String column)
    {
        if (column.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
            try {
                if (PARSER.createExpression(column) instanceof Identifier) return column;
            }
            catch (RuntimeException ignored) {
                // SQL keywords and literals must not turn a column check into a constant.
            }
        }
        throw WorkspaceApiException.badRequest("INVALID_PREP_QUALITY", "质量规则需要合法的字段名，不能使用 SQL 表达式");
    }

    private static String requireSafeIdent(String value, String label)
    {
        String ident = SqlSafetyGuard.requireSafeIdent(value, label);
        if (ident.contains("-") || ident.contains("$")) {
            throw WorkspaceApiException.badRequest("INVALID_IDENTIFIER", label + "仅支持字母、数字及下划线");
        }
        return ident;
    }

    private static String compileSelectCols(String src, JsonNode step)
    {
        JsonNode cols = step.get("columns");
        if (cols == null || !cols.isArray() || cols.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "选择字段步骤至少需要一个字段");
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
            case "CONTAINS" -> "CAST(" + col + " AS VARCHAR) LIKE '%" + val.replace("'", "''")
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%' ESCAPE '!'";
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
        try {
            if (!scalar(PARSER.createExpression(expr))) throw new IllegalArgumentException();
        }
        catch (RuntimeException | StackOverflowError ignored) {
            throw WorkspaceApiException.badRequest("INVALID_DERIVE_EXPR", "派生列仅支持当前结果上的单个计算表达式，不能引用其他查询或参数");
        }
        return "SELECT *, (" + expr + ") AS " + alias + "\nFROM " + src;
    }

    private static boolean scalar(Node node)
    {
        if (node instanceof Query || node instanceof Parameter) return false;
        if (node instanceof FunctionCall call && FORBIDDEN_FUNCTIONS.contains(call.getName().getSuffix().toLowerCase(Locale.ROOT))) {
            return false;
        }
        for (Node child : node.getChildren()) {
            if (!scalar(child)) return false;
        }
        return true;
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

    private record Sort(String column, String direction)
    {
        String clause(String qualifier) { return "\nORDER BY " + qualifier + column + " " + direction; }

        boolean retainedBy(JsonNode select)
        {
            for (JsonNode field : select.path("columns")) {
                if (column.equalsIgnoreCase(field.asText("").trim())) return true;
            }
            return false;
        }
    }

    private static Sort sortStep(JsonNode step)
    {
        String col = requireSafeIdent(step.path("column").asText(""), "排序字段");
        String dir = step.path("direction").asText("DESC").trim().toUpperCase(Locale.ROOT);
        if (!dir.equals("ASC") && !dir.equals("DESC")) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "排序方向仅支持 ASC 或 DESC");
        }
        return new Sort(col, dir);
    }

    private static String compileLimit(String src, JsonNode step, Sort sort)
    {
        JsonNode limit = step.path("limit");
        if (!limit.isIntegralNumber() || !limit.canConvertToInt() || limit.intValue() < 1) {
            throw WorkspaceApiException.badRequest("INVALID_PREP_STEP", "限制行数必须为正整数");
        }
        return "SELECT *\nFROM " + src + (sort == null ? "" : sort.clause("")) + "\nLIMIT " + limit.intValue();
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
