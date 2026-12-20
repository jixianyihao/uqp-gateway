package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates and safely binds job-level key/value parameters across Direct, Hosted Airflow 3, and Enterprise Git Airflow 3 runs.
 *
 * <p>Security model mirrors {@link io.uqp.workspace.api.SavedQueryParameters}:
 * <ul>
 *   <li>Parameter keys are strictly ASCII identifiers ({@code [a-zA-Z][a-zA-Z0-9_]{0,63}}), excluding {@code business_date} and credential names.</li>
 *   <li>Values are printable scalars (&le; 256 chars) with no control characters, Jinja markers ({@code {{}, {%}, {#}}), or nested {@code ${...}}.</li>
 *   <li>In SQL templates, string placeholders must occupy an entire single-quoted literal ({@code '${key}'}) and are escaped via {@code ' -> ''};
 *       unquoted placeholders ({@code ${key}}) accept strict numbers only. Identifiers and comments never accept parameter substitution.</li>
 * </ul>
 */
public final class JobParameters
{
    public static final int MAX_PARAMS = 32;
    public static final int MAX_VALUE_LEN = 256;

    private static final Pattern KEY_PATTERN = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,63}");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9_]{0,63})}");
    private static final Pattern NUMBER = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");
    private static final Set<String> FORBIDDEN_KEYS = Set.of(
            "business_date", "token", "bearertoken", "sessioncookie", "cookie",
            "authorization", "ssotoken", "accesstoken", "password", "secret", "apikey");

    private JobParameters() {}

    /**
     * Validates and canonicalizes a declared job parameter map (sorted by key for deterministic approval hashes).
     */
    public static Map<String, String> normalize(JsonNode node)
    {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw invalid("作业参数必须是键值对 JSON 对象");
        }
        if (node.size() > MAX_PARAMS) {
            throw invalid("单个作业最多配置 " + MAX_PARAMS + " 个参数");
        }
        Map<String, String> sorted = new TreeMap<>();
        var fields = node.properties();
        for (var entry : fields) {
            String key = validateKey(entry.getKey());
            JsonNode valNode = entry.getValue();
            if (valNode == null || valNode.isNull() || valNode.isObject() || valNode.isArray()) {
                throw invalid("作业参数 " + key + " 的值必须是字符串或标量");
            }
            String value = validateValue(key, valNode.isTextual() ? valNode.textValue() : valNode.asText());
            sorted.put(key, value);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
    }

    /**
     * Validates a declared map read back from a Java Map (e.g. from {@code jobRow} or {@code EtlRelease}).
     */
    public static Map<String, String> fromMap(Object raw)
    {
        if (raw == null) {
            return Map.of();
        }
        if (raw instanceof JsonNode node) {
            return normalize(node);
        }
        if (raw instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                return Map.of();
            }
            if (map.size() > MAX_PARAMS) {
                throw invalid("单个作业最多配置 " + MAX_PARAMS + " 个参数");
            }
            Map<String, String> sorted = new TreeMap<>();
            for (var e : map.entrySet()) {
                String key = validateKey(String.valueOf(e.getKey()));
                if (e.getValue() == null || e.getValue() instanceof Map<?, ?> || e.getValue() instanceof List<?>) {
                    throw invalid("作业参数 " + key + " 的值必须是字符串或标量");
                }
                sorted.put(key, validateValue(key, String.valueOf(e.getValue())));
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
        }
        throw invalid("作业参数格式无效");
    }

    /**
     * Validates optional runtime parameter overrides for a manual run.
     * Callers may only override keys declared in the job's approved parameter set.
     */
    public static Map<String, String> mergeOverrides(Map<String, String> declared, JsonNode overridesNode)
    {
        Map<String, String> overrides = normalize(overridesNode);
        if (overrides.isEmpty()) {
            return declared;
        }
        if (declared.isEmpty()) {
            throw invalid("该作业未声明默认参数，无法传入运行时参数覆盖");
        }
        Map<String, String> merged = new LinkedHashMap<>(declared);
        for (var e : overrides.entrySet()) {
            if (!declared.containsKey(e.getKey())) {
                throw invalid("运行时参数 " + e.getKey() + " 未在作业已声明参数列表中，已被拒绝");
            }
            merged.put(e.getKey(), e.getValue());
        }
        return Collections.unmodifiableMap(merged);
    }

    /**
     * Validates all task SQL templates against the declared job parameter map.
     * When {@code parameters} is empty, skips scanning to preserve full compatibility with legacy jobs.
     */
    public static void validateTasks(JsonNode tasks, Map<String, String> parameters)
    {
        if (parameters == null || parameters.isEmpty() || tasks == null || !tasks.isArray()) {
            return;
        }
        boolean hasBusinessDate = tasks.valueStream().anyMatch(t -> t.has("businessDateOffsetDays"));
        for (JsonNode task : tasks) {
            String sql = task.path("sql").asText("");
            if (sql.isEmpty()) {
                continue;
            }
            if (hasBusinessDate) {
                // Business-date jobs pass parameters via Airflow conf["parameters"] without mixing non-date ${...} into SQL.
                continue;
            }
            bind(sql, parameters);
        }
    }

    /**
     * Safely substitutes declared job parameters in SQL using strict literal/numeric lexing.
     * Preserves {@code ${business_date}} untouched if encountered.
     */
    public static String bind(String sql, Map<String, String> parameters)
    {
        if (sql == null || sql.isEmpty() || parameters == null || parameters.isEmpty() || !sql.contains("${")) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            // Line comments verbatim
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = i + 2;
                while (end < n && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
                    end++;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // Block comments verbatim
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                out.append(sql, i, stop);
                i = stop;
                continue;
            }
            // Double-quoted or backtick identifiers: never allow parameter interpolation
            if (c == '"' || c == '`') {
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
                String ident = sql.substring(i, end);
                if (containsDeclaredPlaceholder(ident, parameters)) {
                    throw invalid("标识符内不允许使用作业参数占位符");
                }
                out.append(ident);
                i = end;
                continue;
            }
            // Single-quoted string literal: allow exact '${key}' as the whole literal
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
                        if (parameters.containsKey(name)) {
                            String val = parameters.get(name);
                            out.append('\'').append(val.replace("'", "''")).append('\'');
                            i = end;
                            continue;
                        }
                        if (!"business_date".equals(name)) {
                            throw invalid("SQL 引用了未声明的作业参数：" + name);
                        }
                    }
                    else if (containsDeclaredPlaceholder(inner, parameters)) {
                        throw invalid("作业文本参数须单独置于一对单引号内（如 '${region}'），不可与其他字符拼接");
                    }
                }
                out.append(literal);
                i = end;
                continue;
            }
            // Unquoted placeholder: numeric values only
            if (c == '$' && i + 1 < n && sql.charAt(i + 1) == '{') {
                Matcher m = VARIABLE.matcher(sql);
                m.region(i, n);
                if (m.lookingAt()) {
                    String name = m.group(1);
                    if (parameters.containsKey(name)) {
                        String val = parameters.get(name);
                        if (!NUMBER.matcher(val).matches()) {
                            throw invalid("作业参数 " + name + " 的值不是纯数字，非数字参数须写在单引号内（'${" + name + "}'）");
                        }
                        out.append(' ').append(val).append(' ');
                        i = m.end();
                        continue;
                    }
                    if (!"business_date".equals(name)) {
                        throw invalid("SQL 引用了未声明的作业参数：" + name);
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean containsDeclaredPlaceholder(String text, Map<String, String> parameters)
    {
        Matcher m = VARIABLE.matcher(text);
        while (m.find()) {
            if (parameters.containsKey(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    private static String validateKey(String raw)
    {
        if (raw == null || !KEY_PATTERN.matcher(raw).matches()) {
            throw invalid("作业参数名必须以字母开头，仅含字母、数字和下划线（不超过 64 字符）");
        }
        if (FORBIDDEN_KEYS.contains(raw.toLowerCase(Locale.ROOT))) {
            throw invalid("作业参数名不能使用保留字段或凭据字段：" + raw);
        }
        return raw;
    }

    private static String validateValue(String key, String raw)
    {
        if (raw == null) {
            throw invalid("作业参数 " + key + " 不能为空");
        }
        if (raw.length() > MAX_VALUE_LEN) {
            throw invalid("作业参数 " + key + " 的值不能超过 " + MAX_VALUE_LEN + " 个字符");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw invalid("作业参数 " + key + " 不能包含控制字符或换行符");
            }
        }
        if (raw.contains("{{") || raw.contains("{%") || raw.contains("{#") || raw.contains("${")) {
            throw invalid("作业参数 " + key + " 不能包含模板表达式（{{ / {% / {# / ${）");
        }
        return raw;
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_JOB_PARAMETERS", message);
    }
}
