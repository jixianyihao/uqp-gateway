package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/** A single date for the whole run, explicitly enabled on every task in the frozen definition. */
public final class JobBusinessDate
{
    private static final String OFFSET = "businessDateOffsetDays";
    private static final String PARAMETER = "${business_date}";
    private static final Pattern LITERAL = Pattern.compile(
            "(?<![\\p{L}\\p{N}_$.])(?i:DATE)[ \\t\\r\\n]+'" + Pattern.quote(PARAMETER) + "'(?!['\\p{L}\\p{N}_$])");

    private JobBusinessDate() {}

    public static Integer offset(JsonNode tasks)
    {
        if (tasks == null || !tasks.isArray()) throw invalid("作业任务必须是数组");
        // Never infer opt-in from SQL. Older approved jobs may contain literal template text.
        if (tasks.valueStream().noneMatch(task -> task.has(OFFSET))) return null;
        Integer offset = readOffset(tasks.get(0));
        boolean used = false;
        for (JsonNode task : tasks) {
            if (offset == null || !offset.equals(readOffset(task))) {
                throw invalid("所有任务必须设置相同的业务日期偏移，取值为 -31 到 0 的整数");
            }
            if (task.hasNonNull("queryId") && (!task.get("queryId").isTextual() || !task.get("queryId").textValue().trim().isEmpty())) {
                throw invalid("业务日期仅支持内联 SQL，请先移除保存查询的引用");
            }
            for (var field : task.properties()) {
                if (!field.getKey().equals("sql") && field.getValue().isTextual() && field.getValue().textValue().contains("${")) {
                    throw invalid("业务日期参数只能出现在 SQL 的日期字面量中");
                }
            }
            used |= checkTemplate(task.path("sql").asText(""));
        }
        if (!used) throw invalid("至少一个任务需要在 SQL 中使用 DATE '" + PARAMETER + "'");
        return offset;
    }

    // Read paths tolerate malformed historical rows and expose only validated scalar values.
    static Integer readOffset(JsonNode task)
    {
        JsonNode value = task.path(OFFSET);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) return null;
        int days = value.intValue();
        return days >= -31 && days <= 0 ? days : null;
    }

    static LocalDate tryParse(String date)
    {
        if (date == null || date.length() != 10) return null;
        try {
            LocalDate value = LocalDate.parse(date);
            return value.getYear() >= 1900 && value.toString().equals(date) ? value : null;
        }
        catch (DateTimeParseException ignored) {
            return null;
        }
    }

    public static LocalDate parse(String date)
    {
        LocalDate value = tryParse(date);
        if (value == null) throw invalid("业务日期须为 1900 至 9999 年间的有效日期，格式为 YYYY-MM-DD");
        return value;
    }

    /** For a template already checked by offset(). The only substitution is an ISO date. */
    public static String bind(String sql, LocalDate date)
    {
        return sql.replace(PARAMETER, date.toString());
    }

    private static boolean checkTemplate(String sql)
    {
        if (sql.contains("{{") || sql.contains("{%") || sql.contains("{#")) {
            throw invalid("业务日期任务不支持其他模板表达式");
        }
        int marker = sql.indexOf("${");
        if (marker < 0) return false;
        var literal = LITERAL.matcher(sql).useTransparentBounds(true);
        // Track the next raw marker even when skipping SQL comments, strings and identifiers.
        // Only consuming a complete DATE literal can advance it.
        for (int i = 0; marker >= 0; ) {
            if (i >= marker) throw invalid("业务日期只允许写作 DATE '" + PARAMETER + "'，不可放在注释、标识符或其他文本中");
            char c = sql.charAt(i);
            if (sql.startsWith("--", i)) {
                i += 2;
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
            }
            else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0 || sql.substring(i + 2, end).contains("/*")) throw invalid("业务日期模板不支持嵌套或未闭合的注释");
                i = end + 2;
            }
            else if (c == '\'' || c == '"' || c == '`') {
                // Consecutive escaped quotes close and reopen a span without admitting a token.
                int end = sql.indexOf(c, i + 1);
                if (end < 0 || sql.charAt(end - 1) == '\\') throw invalid("业务日期模板中存在未闭合或有歧义的引号");
                i = end + 1;
            }
            else if (sql.startsWith("$$", i)) {
                throw invalid("业务日期模板不支持美元符号引号");
            }
            else if ((c == 'D' || c == 'd') && literal.region(i, sql.length()).lookingAt()) {
                i = literal.end();
                marker = sql.indexOf("${", i);
            }
            else {
                i++;
            }
        }
        return true;
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_BUSINESS_DATE", message);
    }
}
