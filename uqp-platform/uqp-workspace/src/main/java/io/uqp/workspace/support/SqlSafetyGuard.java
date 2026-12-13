package io.uqp.workspace.support;

import io.uqp.workspace.WorkspaceApiException;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure SQL safety checks, identifier validation, and markdown SQL extraction.
 */
public final class SqlSafetyGuard
{
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$-]{0,127}$");
    private static final Pattern SQL_FENCE = Pattern.compile("```(?:sql)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORBIDDEN_KW = Pattern.compile(
            "(?i)\\b(DROP|DELETE|INSERT|UPDATE|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|MERGE|CALL|EXEC)\\b");
    private static final Set<String> READ_ONLY_PREFIXES = Set.of(
            "SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "EXPLAIN", "VALUES");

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
        String cleaned = sql
                .replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)--[^\\n]*", " ")
                .trim();
        if (cleaned.isEmpty()) {
            return false;
        }
        while (cleaned.endsWith(";")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.contains(";")) {
            return false;
        }
        String firstWord = cleaned.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        if (!READ_ONLY_PREFIXES.contains(firstWord)) {
            return false;
        }
        return !containsForbiddenKeyword(cleaned);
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
