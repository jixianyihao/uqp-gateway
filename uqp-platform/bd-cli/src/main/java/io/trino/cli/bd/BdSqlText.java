package io.trino.cli.bd;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SQL text helpers for the local history: normalized hash, table hints, ${var} placeholders. */
final class BdSqlText
{
    private static final Pattern TABLE_AFTER_KEYWORD = Pattern.compile(
            "(?i)\\b(from|join|into|update|table|using)\\s+([A-Za-z_][\\w$]*(?:\\s*\\.\\s*[A-Za-z_][\\w$]*){0,2})");
    private static final Set<String> NOT_TABLES = Set.of("select", "lateral", "unnest", "values", "table", "with");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern WORKSPACE_NUMBER = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");
    private static final int MAX_WORKSPACE_SQL_LENGTH = 262144;
    private static final int MAX_TABLES = 20;

    private BdSqlText() {}

    /** Whitespace runs become one space; trailing semicolons are dropped. */
    static String normalize(String sql)
    {
        String text = sql.strip().replaceAll("\\s+", " ");
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).strip();
        }
        return text;
    }

    static String hash(String sql)
    {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalize(sql).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Best-effort list of the tables a statement names (after FROM, JOIN, INTO, UPDATE, TABLE, USING),
     * lower case and comma separated, for search and "frequent tables"; not used for any decision.
     */
    static String tablesHint(String sql)
    {
        String text = withoutLiteralsAndComments(sql);
        Matcher matcher = TABLE_AFTER_KEYWORD.matcher(text);
        Set<String> tables = new LinkedHashSet<>();
        while (matcher.find() && tables.size() < MAX_TABLES) {
            String keyword = matcher.group(1).toLowerCase(Locale.ROOT);
            String name = matcher.group(2).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            // "FROM unnest(...)" or "JOIN f(...)" is a function call, while "INTO t (a, b)" lists columns
            boolean functionCall = (keyword.equals("from") || keyword.equals("join")) && nextNonBlank(text, matcher.end()) == '(';
            if (NOT_TABLES.contains(name) || functionCall) {
                continue;
            }
            tables.add(name);
        }
        return String.join(",", tables);
    }

    private static char nextNonBlank(String text, int from)
    {
        for (int i = from; i < text.length(); i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                return text.charAt(i);
            }
        }
        return 0;
    }

    /** String literals become blanks, quoted identifiers lose their quotes, comments disappear. */
    static String withoutLiteralsAndComments(String sql)
    {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
                i++;
                out.append(' ');
            }
            else if (c == '"' || c == '`') {
                int close = sql.indexOf(c, i + 1);
                int end = close < 0 ? n : close;
                out.append(sql, i + 1, end);
                i = end + 1;
            }
            else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int newline = sql.indexOf('\n', i);
                i = newline < 0 ? n : newline;
                out.append(' ');
            }
            else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                out.append(' ');
            }
            else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** Names of the ${var} placeholders, sorted. */
    static Set<String> placeholders(String sql)
    {
        Set<String> names = new TreeSet<>();
        Matcher matcher = PLACEHOLDER.matcher(sql);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    /** Replaces every ${var}; a placeholder without a value or with unsafe SQL tokens is an error. */
    static String substitute(String sql, Map<String, String> values)
    {
        List<String> missing = new ArrayList<>();
        for (String name : placeholders(sql)) {
            if (!values.containsKey(name) || values.get(name) == null) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("书签里的变量没有给值：" + String.join("、", missing) + "（用 --var 名称=值 提供）");
        }
        Matcher matcher = PLACEHOLDER.matcher(sql);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = values.get(name);
            validateVariableValue(name, value, inSingleQuotedLiteral(sql, matcher.start()));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Mirrors Workspace SavedQueryParameters. Local bookmarks keep their legacy template syntax. */
    static String bindWorkspace(String sql, Map<String, String> values)
    {
        Set<String> used = new HashSet<>();
        Matcher matches = PLACEHOLDER.matcher(sql);
        StringBuilder out = new StringBuilder();
        while (matches.find()) {
            String name = matches.group(1);
            String value = values.get(name);
            if (value == null) {
                throw new IllegalArgumentException("缺少工作台查询参数 " + name + "，请用 --var 名称=值 提供");
            }
            if (value.length() > 1024 || value.chars().anyMatch(Character::isISOControl) || value.contains(";")
                    || value.contains("--") || value.contains("/*") || value.contains("*/")) {
                throw new IllegalArgumentException("参数 " + name + " 包含不允许的字符或长度超过 1024");
            }
            boolean quoted = matches.start() > 0 && matches.end() < sql.length()
                    && sql.charAt(matches.start() - 1) == '\'' && sql.charAt(matches.end()) == '\'';
            if (!quoted && !WORKSPACE_NUMBER.matcher(value).matches()) {
                throw new IllegalArgumentException("参数 " + name + " 只允许数字，文本占位符须单独置于一对单引号内");
            }
            used.add(name);
            // Keep a signed number separate from surrounding operators, especially a preceding minus.
            String replacement = quoted ? value.replace("'", "''") : " " + value + " ";
            matches.appendReplacement(out, Matcher.quoteReplacement(replacement));
            if (out.length() > MAX_WORKSPACE_SQL_LENGTH) {
                throw new IllegalArgumentException("替换后的查询过长");
            }
        }
        if (used.size() != values.size()) {
            throw new IllegalArgumentException("存在查询未使用的 --var 参数");
        }
        if (matches.appendTail(out).length() > MAX_WORKSPACE_SQL_LENGTH) {
            throw new IllegalArgumentException("替换后的查询过长");
        }
        return out.toString();
    }

    private static void validateVariableValue(String name, String value, boolean insideSingleQuotes)
    {
        if (value.indexOf('\0') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0
                || value.indexOf(';') >= 0
                || value.contains("--")
                || value.contains("/*")
                || value.contains("*/")) {
            throw new IllegalArgumentException("变量 " + name + " 的值包含不允许的 SQL 字符或注释标记（;、--、/*、*/、换行、NUL）");
        }
        if (value.indexOf('\'') >= 0) {
            if (insideSingleQuotes || !isSingleQuotedLiteral(value)) {
                throw new IllegalArgumentException("变量 " + name + " 的值包含不安全的单引号（可能破坏 SQL 字符串边界）");
            }
        }
    }

    /** True when value is a single complete SQL single-quoted literal (any inner quotes must be doubled). */
    private static boolean isSingleQuotedLiteral(String value)
    {
        if (value.length() < 2 || value.charAt(0) != '\'' || value.charAt(value.length() - 1) != '\'') {
            return false;
        }
        int i = 1;
        int end = value.length() - 1;
        while (i < end) {
            if (value.charAt(i) == '\'') {
                if (i + 1 < end && value.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return false;
            }
            i++;
        }
        return true;
    }

    /** True when the given offset in sql lies inside a single-quoted SQL string literal. */
    private static boolean inSingleQuotedLiteral(String sql, int position)
    {
        int i = 0;
        boolean inSingle = false;
        while (i < position) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < position && sql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inSingle = false;
                }
                i++;
            }
            else if (c == '\'') {
                inSingle = true;
                i++;
            }
            else if (c == '"' || c == '`') {
                int close = sql.indexOf(c, i + 1);
                if (close < 0 || close >= position) {
                    return false;
                }
                i = close + 1;
            }
            else if (c == '-' && i + 1 < position && sql.charAt(i + 1) == '-') {
                int newline = sql.indexOf('\n', i);
                if (newline < 0 || newline >= position) {
                    return false;
                }
                i = newline + 1;
            }
            else if (c == '/' && i + 1 < position && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                if (close < 0 || close + 2 > position) {
                    return false;
                }
                i = close + 2;
            }
            else {
                i++;
            }
        }
        return inSingle;
    }

    /** At most maxBytes of UTF-8, cut on a character boundary. */
    static String truncateUtf8(String text, int maxBytes)
    {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }
}
