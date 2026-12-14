package io.uqp.workspace.domain.engineering;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The same display policy applies to live Airflow logs and previously cached task output. */
final class JobLogRedactor
{
    private static final int MAX_CHARS = 8000;
    private static final String MASK = "[REDACTED]";
    private static final String TRUNCATED = "\n[truncated]";
    private static final String ASSIGN = "[\\\\\"']*+\\h*+[:=]\\h*+";
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:authorization|(?:set[-_]?|session[-_]?)?cookie|uqp_(?:workspace|console)_session"
                    + "|(?:(?:bearer|access|refresh|id|auth|api)[-_]?)?token|api[-_]?key"
                    + "|(?:client[-_]?)?secret(?:[-_]?(?:access[-_]?)?key)?|(?:db[-_]?)?password|passwd|pwd)" + ASSIGN
                    + "|\\b(?:bearer|basic)\\h++");
    private static final Pattern SQL = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:(?:raw|compiled|rendered|executed)?sql(?:[-_]?(?:text|statement|query))?|query|statement)" + ASSIGN
                    + "|\\b(?:select|insert\\h++(?:into|overwrite)|delete\\h++from|merge\\h++into|update\\h++\\S++\\h++set"
                    + "|with\\h++(?:recursive\\h++)?[^\\s(]++\\h++as(?=\\h*+\\(|$)|call(?=\\h++[^\\s(]++\\h*+\\()"
                    + "|show\\h++(?:create|tables|columns|schemas|catalogs)|(?:create|alter|drop|truncate)\\h++"
                    + "(?:or\\h++replace\\h++)?(?:table|schema|database|view|function)\\b)(?=\\W|$)");
    private static final Pattern LOG_START = Pattern.compile(
            "(?i)^\\h*+(?:\\[?\\d{4}-\\d{2}-\\d{2}[T ]|\\[?(?:trace|debug|info|warn(?:ing)?|error|critical|failed|success)\\b)");

    private JobLogRedactor() {}

    static String redact(String raw)
    {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        // Bound scanning as well as output. Never return the unexamined tail of a long field.
        String prefix = raw.substring(0, Math.min(raw.length(), MAX_CHARS));
        StringBuilder out = new StringBuilder(prefix.length());
        boolean continuation = false;
        for (String line : prefix.split("\\R", -1)) {
            if (continuation && !LOG_START.matcher(line).find()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            // SQL can span arbitrary lines and contain quotes, commas and semicolons. Only
            // resume at a fresh log entry, never at a guessed SQL delimiter.
            Matcher sql = SQL.matcher(line);
            continuation = sql.find();
            String diagnostic = continuation ? line.substring(0, sql.start()) : line;
            boolean missingValue = appendDiagnostic(out, diagnostic);
            if (continuation) {
                out.append(MASK);
            }
            continuation |= missingValue;
        }
        if (prefix.length() < raw.length() || out.length() > MAX_CHARS) {
            int end = Math.min(out.length(), MAX_CHARS - TRUNCATED.length());
            if (end > 0 && Character.isHighSurrogate(out.charAt(end - 1))) {
                end--;
            }
            out.setLength(end);
            out.append(TRUNCATED);
        }
        return out.toString();
    }

    /** Preserve adjacent diagnostic fields in quoted JSON/Python dictionaries and URL parameters. */
    private static boolean appendDiagnostic(StringBuilder out, String line)
    {
        Matcher secret = SECRET.matcher(line);
        int start = 0;
        while (secret.find(start)) {
            int value = secret.end();
            out.append(line, start, value);
            if (value == line.length()) {
                out.append(MASK);
                return true;
            }
            char quote = line.charAt(value);
            if (quote == '"' || quote == '\'') {
                out.append(quote).append(MASK).append(quote);
                int end = value + 1;
                while (end < line.length() && line.charAt(end) != quote) {
                    end += line.charAt(end) == '\\' ? 2 : 1;
                }
                if (end >= line.length()) {
                    return true;
                }
                start = end + 1;
                if (start < line.length() && line.charAt(start) == ';') {
                    // A quoted first cookie does not make the remaining cookies public.
                    return false;
                }
            }
            else if (secret.start() > 0 && "?&".indexOf(line.charAt(secret.start() - 1)) >= 0) {
                out.append(MASK);
                start = line.indexOf('&', value);
                if (start < 0) {
                    return false;
                }
            }
            else {
                // In particular a Cookie header may contain several semicolon-separated credentials.
                out.append(MASK);
                return false;
            }
        }
        out.append(line, start, line.length());
        return false;
    }
}
