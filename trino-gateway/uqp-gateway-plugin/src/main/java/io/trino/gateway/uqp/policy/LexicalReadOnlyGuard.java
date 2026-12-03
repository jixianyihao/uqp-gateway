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

/**
 * Sub-millisecond lexical read-only guard for stateless serving queries.
 * Strips leading whitespace/comments, allows only SELECT / WITH / EXPLAIN / SHOW,
 * and rejects multi-statement semicolons or file-export clauses outside literals.
 * EXPLAIN ANALYZE (it runs the statement), WITH SESSION / WITH FUNCTION and a WITH clause followed by a write are refused.
 */
public final class LexicalReadOnlyGuard
{
    private static final Set<String> ALLOWED_HEADS = Set.of("SELECT", "WITH", "EXPLAIN", "SHOW");
    // Statements a WITH clause may precede in MySQL and Spark; none of them is read-only
    private static final Set<String> WRITE_WORDS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "CREATE", "DROP", "ALTER", "TRUNCATE");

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
        if (i >= len) {
            return new GuardResult(false, "SQL 为空");
        }

        // Extract first keyword (allow leading '(' for parenthesized SELECT)
        int kwStart = i;
        while (kwStart < len && sql.charAt(kwStart) == '(') {
            kwStart = skipLeadingWhitespaceAndComments(sql, kwStart + 1);
        }
        int kwEnd = kwStart;
        while (kwEnd < len && Character.isLetter(sql.charAt(kwEnd))) {
            kwEnd++;
        }
        String head = sql.substring(kwStart, kwEnd).toUpperCase(Locale.ENGLISH);
        if (!ALLOWED_HEADS.contains(head)) {
            return new GuardResult(false, "网站入口只允许只读查询（SELECT、WITH、EXPLAIN、SHOW），当前语句以 " + (head.isEmpty() ? "未知内容" : head) + " 开头");
        }

        // Scan outside string/identifier quotes & comments for multi-statement semicolons or INTO OUTFILE
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean seenSemicolon = false;
        StringBuilder unquoted = new StringBuilder(len);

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
                if (c == '"') {
                    inDoubleQuote = false;
                }
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    inBacktick = false;
                }
                continue;
            }
            // Comments outside quotes
            if (c == '-' && p + 1 < len && sql.charAt(p + 1) == '-') {
                p += 2;
                while (p < len && sql.charAt(p) != '\n') {
                    p++;
                }
                unquoted.append(' ');
                continue;
            }
            if (c == '/' && p + 1 < len && sql.charAt(p + 1) == '*') {
                p += 2;
                while (p + 1 < len && !(sql.charAt(p) == '*' && sql.charAt(p + 1) == '/')) {
                    p++;
                }
                p++;
                unquoted.append(' ');
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                unquoted.append(' ');
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                unquoted.append(' ');
                continue;
            }
            if (c == '`') {
                inBacktick = true;
                unquoted.append(' ');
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
            unquoted.append(c);
        }

        String normalized = unquoted.toString().toUpperCase(Locale.ENGLISH).replaceAll("\\s+", " ");
        if (normalized.contains(" INTO OUTFILE ") || normalized.contains(" INTO DUMPFILE ")) {
            return new GuardResult(false, "只读模式下不允许导出文件（INTO OUTFILE / INTO DUMPFILE）");
        }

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
        return new GuardResult(true, "OK");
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
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
            }
            else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(len, i + 2);
            }
            else {
                break;
            }
        }
        return i;
    }
}
