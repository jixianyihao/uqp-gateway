package io.uqp.workspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** bd-cli placeholders are values only. No identifiers, predicates or arbitrary SQL fragments. */
public final class SavedQueryParameters
{
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern NUMBER = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");

    private SavedQueryParameters() {}

    /** Scheduled queries have no interactive value prompt. Use the same lexer as Run. */
    public static void requireSchedulable(String sql)
    {
        if (sql.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_TASK_SQL", "请先保存可执行的 SQL");
        }
        if (!sql.contains("${")) return;
        try {
            bind(sql, null);
        }
        catch (WorkspaceApiException error) {
            throw WorkspaceApiException.badRequest("INVALID_QUERY_PARAMETERS", "含未绑定参数的查询暂不可调度，请先保存不含参数的 SQL");
        }
    }

    /**
     * Replaces unquoted numeric placeholders ({@code ${name}}) with a neutral numeric literal ({@code 0}) while
     * preserving comments, identifiers, and quoted string literals verbatim so {@code SqlSafetyGuard.isReadOnlySql}
     * can parse the template with the real Trino AST parser.
     */
    static String renderForReadOnlyCheck(String sql)
    {
        if (sql == null || !sql.contains("${")) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = i + 2;
                while (end < n && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
                    end++;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                out.append(sql, i, stop);
                i = stop;
                continue;
            }
            if (c == '"' || c == '\'') {
                int end = i + 1;
                while (end < n) {
                    if (sql.charAt(end) == c) {
                        if (end + 1 < n && sql.charAt(end + 1) == c) {
                            end += 2;
                            continue;
                        }
                        end++;
                        break;
                    }
                    end++;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '$' && i + 1 < n && sql.charAt(i + 1) == '{') {
                Matcher m = VARIABLE.matcher(sql);
                m.region(i, n);
                if (m.lookingAt()) {
                    out.append(" 0 ");
                    i = m.end();
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    static String bind(String sql, JsonNode parameters)
    {
        if (parameters != null && !parameters.isObject()) {
            throw invalid("参数必须以名称和值组成的对象提交");
        }
        Set<String> used = new HashSet<>();
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            // Skip line comments verbatim
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = i + 2;
                while (end < n && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
                    end++;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // Skip block comments verbatim
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                out.append(sql, i, stop);
                i = stop;
                continue;
            }
            // Double-quoted identifier: placeholders inside identifiers are forbidden
            if (c == '"') {
                int end = i + 1;
                while (end < n) {
                    if (sql.charAt(end) == '"') {
                        if (end + 1 < n && sql.charAt(end + 1) == '"') {
                            end += 2;
                            continue;
                        }
                        end++;
                        break;
                    }
                    end++;
                }
                String ident = sql.substring(i, end);
                if (VARIABLE.matcher(ident).find()) {
                    throw invalid("双引号标识符内不允许使用参数占位符");
                }
                out.append(ident);
                i = end;
                continue;
            }
            // Single-quoted string literal: allow ONLY exact '${name}' as the whole literal
            if (c == '\'') {
                int end = i + 1;
                boolean closed = false;
                while (end < n) {
                    if (sql.charAt(end) == '\'') {
                        if (end + 1 < n && sql.charAt(end + 1) == '\'') {
                            end += 2;
                            continue;
                        }
                        closed = true;
                        end++;
                        break;
                    }
                    end++;
                }
                String literal = sql.substring(i, end);
                if (closed) {
                    String inner = literal.substring(1, literal.length() - 1);
                    Matcher full = VARIABLE.matcher(inner);
                    if (full.matches()) {
                        String name = full.group(1);
                        String text = readValidParam(parameters, name);
                        used.add(name);
                        out.append('\'').append(text.replace("'", "''")).append('\'');
                        checkLength(out.length());
                        i = end;
                        continue;
                    }
                    if (VARIABLE.matcher(inner).find()) {
                        throw invalid("文本占位符须单独置于一对单引号内，不可与其他字符拼接");
                    }
                }
                out.append(literal);
                i = end;
                continue;
            }
            // Unquoted placeholder: numeric only
            if (c == '$' && i + 1 < n && sql.charAt(i + 1) == '{') {
                Matcher m = VARIABLE.matcher(sql);
                m.region(i, n);
                if (m.lookingAt()) {
                    String name = m.group(1);
                    String text = readValidParam(parameters, name);
                    if (!NUMBER.matcher(text).matches()) {
                        throw invalid("参数 " + name + " 只允许数字，文本占位符须单独置于一对单引号内");
                    }
                    used.add(name);
                    // Keep a signed number separate from a preceding minus, just like bd-cli.
                    out.append(' ').append(text).append(' ');
                    checkLength(out.length());
                    i = m.end();
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        if (parameters != null && parameters.size() != used.size()) {
            throw invalid("存在查询未使用的参数，请刷新后重试");
        }
        checkLength(out.length());
        return out.toString();
    }

    private static String readValidParam(JsonNode parameters, String name)
    {
        JsonNode value = parameters == null ? null : parameters.get(name);
        if (value == null || !value.isTextual()) {
            throw invalid("缺少参数 " + name + "，请填写后运行");
        }
        String text = value.asText();
        if (text.length() > 1024 || text.chars().anyMatch(Character::isISOControl) || text.contains(";")
                || text.contains("--") || text.contains("/*") || text.contains("*/")) {
            throw invalid("参数 " + name + " 包含不允许的字符或长度超过 1024");
        }
        return text;
    }

    private static void checkLength(int len)
    {
        if (len > 262144) {
            throw invalid("替换后的查询过长");
        }
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_QUERY_PARAMETERS", message);
    }
}
