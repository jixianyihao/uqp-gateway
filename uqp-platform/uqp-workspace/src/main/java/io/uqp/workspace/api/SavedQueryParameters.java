package io.uqp.workspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** bd-cli placeholders are values only. No identifiers, predicates or arbitrary SQL fragments. */
final class SavedQueryParameters
{
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern NUMBER = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");

    private SavedQueryParameters() {}

    static String bind(String sql, JsonNode parameters)
    {
        if (parameters != null && !parameters.isObject()) {
            throw invalid("参数必须以名称和值组成的对象提交");
        }
        Set<String> used = new HashSet<>();
        Matcher matches = VARIABLE.matcher(sql);
        StringBuilder out = new StringBuilder();
        while (matches.find()) {
            String name = matches.group(1);
            JsonNode value = parameters == null ? null : parameters.get(name);
            if (value == null || !value.isTextual()) {
                throw invalid("缺少参数 " + name + "，请填写后运行");
            }
            String text = value.asText();
            if (text.length() > 1024 || text.chars().anyMatch(Character::isISOControl) || text.contains(";")
                    || text.contains("--") || text.contains("/*") || text.contains("*/")) {
                throw invalid("参数 " + name + " 包含不允许的字符或长度超过 1024");
            }
            boolean quoted = matches.start() > 0 && matches.end() < sql.length()
                    && sql.charAt(matches.start() - 1) == '\'' && sql.charAt(matches.end()) == '\'';
            if (!quoted && !NUMBER.matcher(text).matches()) {
                throw invalid("参数 " + name + " 只允许数字，文本占位符须单独置于一对单引号内");
            }
            used.add(name);
            // Keep a signed number separate from a preceding minus, just like bd-cli.
            String replacement = quoted ? text.replace("'", "''") : " " + text + " ";
            matches.appendReplacement(out, Matcher.quoteReplacement(replacement));
            if (out.length() > 262144) {
                throw invalid("替换后的查询过长");
            }
        }
        if (parameters != null && parameters.size() != used.size()) {
            throw invalid("存在查询未使用的参数，请刷新后重试");
        }
        if (matches.appendTail(out).length() > 262144) {
            throw invalid("替换后的查询过长");
        }
        return out.toString();
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_QUERY_PARAMETERS", message);
    }
}
