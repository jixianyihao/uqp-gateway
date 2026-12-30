package io.uqp.workspace.support;

import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.Explain;
import io.trino.sql.tree.ExplainAnalyze;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.ShowCatalogs;
import io.trino.sql.tree.ShowColumns;
import io.trino.sql.tree.ShowCreate;
import io.trino.sql.tree.ShowFunctions;
import io.trino.sql.tree.ShowSchemas;
import io.trino.sql.tree.ShowSession;
import io.trino.sql.tree.ShowStats;
import io.trino.sql.tree.ShowTables;
import io.trino.sql.tree.Statement;
import io.uqp.workspace.WorkspaceApiException;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure SQL safety checks, identifier validation, and markdown SQL extraction.
 */
public final class SqlSafetyGuard
{
    private static final SqlParser SQL_PARSER = new SqlParser();
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$-]{0,127}$");
    private static final Pattern SQL_FENCE = Pattern.compile("```(?:sql)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORBIDDEN_KW = Pattern.compile(
            "(?i)\\b(DROP|DELETE|INSERT|UPDATE|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|MERGE|CALL|EXEC)\\b");
    private static final Pattern SIMPLE_DESCRIBE = Pattern.compile(
            "(?is)^(?:DESCRIBE|DESC)\\s+(?:EXTENDED\\s+|FORMATTED\\s+)?[A-Za-z0-9_\"`$.-]+$");

    private SqlSafetyGuard() {}

    public static String requireSafeIdent(String raw, String label)
    {
        if (raw == null || raw.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_IDENTIFIER", label + "不能为空");
        }
        String t = raw.trim();
        if (!SAFE_IDENT.matcher(t).matches()) {
            throw WorkspaceApiException.badRequest("INVALID_IDENTIFIER", label + "包含非法字符：" + t);
        }
        return t;
    }

    public static String buildQualifiedTable(String engine, String catalog, String schema, String table)
    {
        String safeTable = requireSafeIdent(table, "数据表名");
        String safeSchema = (schema == null || schema.isBlank()) ? "" : requireSafeIdent(schema, "Schema");
        String safeCatalog = (catalog == null || catalog.isBlank()) ? "" : requireSafeIdent(catalog, "Catalog");
        String eng = engine == null ? "TRINO" : engine.trim().toUpperCase(Locale.ROOT);
        if ("TRINO".equals(eng) && !safeCatalog.isEmpty() && !safeSchema.isEmpty()) {
            return safeCatalog + "." + safeSchema + "." + safeTable;
        }
        if (!safeSchema.isEmpty()) {
            return safeSchema + "." + safeTable;
        }
        return safeTable;
    }

    public static boolean containsForbiddenKeyword(String expr)
    {
        return expr != null && FORBIDDEN_KW.matcher(expr).find();
    }

    public static boolean isReadOnlySql(String sql)
    {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        String trimmed = sql.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            return false;
        }
        try {
            Statement stmt = SQL_PARSER.createStatement(trimmed);
            return isReadOnlyStatement(stmt);
        }
        catch (RuntimeException ignored) {
            // Spark/Hive DESCRIBE EXTENDED/FORMATTED fallback (strictly single-statement, no semicolons or keywords).
            String stripped = stripComments(trimmed);
            return !stripped.contains(";") && SIMPLE_DESCRIBE.matcher(stripped).matches();
        }
    }

    private static boolean isReadOnlyStatement(Statement stmt)
    {
        return switch (stmt) {
            case Query _, ShowTables _, ShowSchemas _, ShowCatalogs _, ShowColumns _,
                 ShowCreate _, ShowStats _, ShowFunctions _, ShowSession _ -> true;
            case Explain e -> isReadOnlyStatement(e.getStatement());
            case ExplainAnalyze ea -> isReadOnlyStatement(ea.getStatement());
            default -> false;
        };
    }

    private static String stripComments(String sql)
    {
        return sql.replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)--[^\\r\\n]*", " ")
                .trim();
    }

    public static String extractSqlFromMarkdown(String content)
    {
        if (content == null) {
            return "";
        }
        Matcher m = SQL_FENCE.matcher(content);
        if (m.find()) {
            return m.group(1).trim().replaceAll(";+$", "");
        }
        return content.trim().replaceAll(";+$", "");
    }
}
