/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Sub-millisecond lexical read-only guard for stateless serving queries.
 * Strips leading whitespace/comments, allows only SELECT / WITH / EXPLAIN / SHOW,
 * and rejects multi-statement semicolons or file-export clauses outside literals.
 * EXPLAIN ANALYZE (it runs the statement), WITH SESSION / WITH FUNCTION and a WITH clause followed by a write are refused.
 */
public final class LexicalReadOnlyGuard
{
    private static final Set<String> ALLOWED_HEADS = Set.of("SELECT", "WITH", "EXPLAIN", "SHOW", "DESCRIBE", "DESC");
    // Statements a WITH clause may precede in MySQL, Doris, ClickHouse and Spark; none of them is read-only
    private static final Set<String> WRITE_WORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "CREATE", "DROP", "ALTER", "TRUNCATE",
            "REPLACE", "LOAD", "CALL", "DO", "SET", "LOCK", "UNLOCK", "KILL");
    private static final Pattern FORBIDDEN_OUTFILE = Pattern.compile("\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b");
    private static final Pattern FORBIDDEN_LOCKING = Pattern.compile("\\bFOR\\s+(?:UPDATE|SHARE)\\b|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b");
    private static final Pattern FORBIDDEN_INTO_VAR = Pattern.compile("\\bINTO\\s*@");

    private static final int ERR_UNCLOSED_COMMENT = -1;
    private static final int ERR_CONDITIONAL_COMMENT = -2;
    private static final int ERR_NESTED_COMMENT = -3;
    private static final int ERR_LINE_CONTINUATION = -4;

    private LexicalReadOnlyGuard() {}

    public record GuardResult(boolean allowed, String reason) {}

    // A word outside quotes, comments and parentheses; a function name is followed by "("
    private record Word(String text, boolean functionCall) {}

    public static GuardResult checkReadOnly(String sql)
    {
        if (sql == null || sql.isBlank()) {
            return new GuardResult(false, "SQL 为空");
        }
        int len = sql.length();
        int i = skipLeadingWhitespaceAndComments(sql, 0);
        if (i < 0) {
            return commentError(i);
        }
        if (i >= len) {
            return new GuardResult(false, "SQL 为空");
        }

        // Extract first keyword (allow leading '(' for parenthesized SELECT)
        int kwStart = i;
        while (kwStart < len && sql.charAt(kwStart) == '(') {
            kwStart = skipLeadingWhitespaceAndComments(sql, kwStart + 1);
            if (kwStart < 0) {
                return commentError(kwStart);
            }
        }
        int kwEnd = kwStart;
        while (kwEnd < len && Character.isLetter(sql.charAt(kwEnd))) {
            kwEnd++;
        }
        String head = sql.substring(kwStart, kwEnd).toUpperCase(Locale.ENGLISH);
        if (!ALLOWED_HEADS.contains(head)) {
            return new GuardResult(false, "在线入口只允许只读查询（SELECT、WITH、EXPLAIN、SHOW、DESCRIBE），当前语句以 " + (head.isEmpty() ? "未知内容" : head) + " 开头");
        }

        // Scan outside string/identifier quotes & comments for multi-statement semicolons or file-export / locking clauses.
        // Uppercase ASCII and collapse whitespace runs in-place to avoid allocating intermediate copies or compiling a regex.
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean seenSemicolon = false;
        boolean lastWasSpace = false;
        StringBuilder unquoted = new StringBuilder(len - kwStart);

        for (int p = kwStart; p < len; p++) {
            char c = sql.charAt(p);
            if (inSingleQuote) {
                if (c == '\\' && p + 1 < len) {
                    p++;
                }
                else if (c == '\'') {
                    if (p + 1 < len && sql.charAt(p + 1) == '\'') {
                        p++;
                    }
                    else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (inDoubleQuote) {
                if (c == '\\' && p + 1 < len) {
                    p++;
                }
                else if (c == '"') {
                    if (p + 1 < len && sql.charAt(p + 1) == '"') {
                        p++;
                    }
                    else {
                        inDoubleQuote = false;
                    }
                }
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    if (p + 1 < len && sql.charAt(p + 1) == '`') {
                        p++;
                    }
                    else {
                        inBacktick = false;
                    }
                }
                continue;
            }
            // Comments outside quotes
            if (c == '-' && p + 1 < len && sql.charAt(p + 1) == '-') {
                int end = scanLineComment(sql, p + 2);
                if (end < 0) {
                    return commentError(end);
                }
                p = end - 1;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == '#') {
                int end = scanLineComment(sql, p + 1);
                if (end < 0) {
                    return commentError(end);
                }
                p = end - 1;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == '/' && p + 1 < len && sql.charAt(p + 1) == '*') {
                int end = scanBlockComment(sql, p);
                if (end < 0) {
                    return commentError(end);
                }
                p = end - 1;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == '`') {
                inBacktick = true;
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
                continue;
            }
            if (c == ';') {
                if (seenSemicolon) {
                    return new GuardResult(false, "一次只能提交一条 SQL");
                }
                seenSemicolon = true;
                continue;
            }
            if (seenSemicolon && !Character.isWhitespace(c)) {
                return new GuardResult(false, "一次只能提交一条 SQL");
            }
            if (Character.isWhitespace(c)) {
                if (!lastWasSpace) {
                    unquoted.append(' ');
                    lastWasSpace = true;
                }
            }
            else {
                unquoted.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
                lastWasSpace = false;
            }
        }

        if (inSingleQuote || inDoubleQuote || inBacktick) {
            return new GuardResult(false, "SQL 中存在未闭合的引号");
        }

        String normalized = unquoted.toString();
        if (FORBIDDEN_OUTFILE.matcher(normalized).find()) {
            return new GuardResult(false, "只读模式下不允许导出文件（INTO OUTFILE / INTO DUMPFILE）");
        }
        if (FORBIDDEN_LOCKING.matcher(normalized).find()) {
            return new GuardResult(false, "只读模式下不允许加锁读取（FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE）");
        }
        if (FORBIDDEN_INTO_VAR.matcher(normalized).find()) {
            return new GuardResult(false, "只读模式下不允许写入会话变量（INTO @var）");
        }

        if ("EXPLAIN".equals(head) || "WITH".equals(head)) {
            List<Word> words = topLevelWords(normalized);
            String second = words.size() > 1 ? words.get(1).text() : "";
            if ("EXPLAIN".equals(head) && "ANALYZE".equals(second)) {
                return new GuardResult(false, "不允许 EXPLAIN ANALYZE：它会真正执行后面的语句");
            }
            if ("WITH".equals(head)) {
                if ("SESSION".equals(second) || "FUNCTION".equals(second)) {
                    return new GuardResult(false, "网站入口不支持 WITH " + second);
                }
                for (Word word : words) {
                    if (!word.functionCall() && WRITE_WORDS.contains(word.text())) {
                        return new GuardResult(false, "WITH 子句后面只能接查询，不能接 " + word.text());
                    }
                }
            }
        }
        return new GuardResult(true, "OK");
    }

    private static GuardResult commentError(int code)
    {
        return switch (code) {
            case ERR_CONDITIONAL_COMMENT -> new GuardResult(false, "只读模式下不允许 MySQL 条件注释（/*! ... */）");
            case ERR_NESTED_COMMENT -> new GuardResult(false, "只读模式下不允许嵌套块注释（/* ... /* ... */）");
            case ERR_LINE_CONTINUATION -> new GuardResult(false, "只读模式下不允许在行注释末尾使用反斜杠续行（\\）");
            default -> new GuardResult(false, "SQL 中存在未闭合的块注释");
        };
    }

    // Upper-cased words outside parentheses, in order
    private static List<Word> topLevelWords(String code)
    {
        List<Word> words = new ArrayList<>();
        int depth = 0;
        int p = 0;
        while (p < code.length()) {
            char c = code.charAt(p);
            if (c == '(') {
                depth++;
                p++;
            }
            else if (c == ')') {
                depth--;
                p++;
            }
            else if (Character.isLetter(c) || c == '_') {
                int start = p;
                while (p < code.length() && (Character.isLetterOrDigit(code.charAt(p)) || code.charAt(p) == '_')) {
                    p++;
                }
                if (depth <= 0) {
                    int next = p;
                    while (next < code.length() && code.charAt(next) == ' ') {
                        next++;
                    }
                    words.add(new Word(code.substring(start, p), next < code.length() && code.charAt(next) == '('));
                }
            }
            else {
                p++;
            }
        }
        return words;
    }

    /**
     * Scans a line comment body starting at {@code start} (right after {@code --} or {@code #}).
     * Rejects backslash line continuation ({@code \\\n} / {@code \\\r\n}) which Spark/Doris lexers treat differently.
     */
    private static int scanLineComment(String sql, int start)
    {
        int len = sql.length();
        int i = start;
        while (i < len && sql.charAt(i) != '\n') {
            i++;
        }
        if (i < len && sql.charAt(i) == '\n') {
            int beforeNewline = i > start && sql.charAt(i - 1) == '\r' ? i - 2 : i - 1;
            if (beforeNewline >= start && sql.charAt(beforeNewline) == '\\') {
                return ERR_LINE_CONTINUATION;
            }
            return i + 1;
        }
        return i;
    }

    /**
     * Scans a block comment starting at {@code start}.
     * Rejects MySQL conditional executable comments ({@code /*!}), nested block comments ({@code /* ... /*}) to prevent
     * MySQL/Doris vs Spark/ClickHouse lexer differentials, and unclosed comments.
     */
    private static int scanBlockComment(String sql, int start)
    {
        int len = sql.length();
        if (start + 2 < len && sql.charAt(start + 2) == '!') {
            return ERR_CONDITIONAL_COMMENT;
        }
        int i = start + 2;
        while (i < len) {
            if (i + 1 < len && sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                if (i + 2 < len && sql.charAt(i + 2) == '!') {
                    return ERR_CONDITIONAL_COMMENT;
                }
                return ERR_NESTED_COMMENT;
            }
            if (i + 1 < len && sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                return i + 2;
            }
            i++;
        }
        return ERR_UNCLOSED_COMMENT;
    }

    private static int skipLeadingWhitespaceAndComments(String sql, int start)
    {
        int len = sql.length();
        int i = start;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            }
            else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int next = scanLineComment(sql, i + 2);
                if (next < 0) {
                    return next;
                }
                i = next;
            }
            else if (c == '#') {
                int next = scanLineComment(sql, i + 1);
                if (next < 0) {
                    return next;
                }
                i = next;
            }
            else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int next = scanBlockComment(sql, i);
                if (next < 0) {
                    return next;
                }
                i = next;
            }
            else {
                break;
            }
        }
        return i;
    }
}
