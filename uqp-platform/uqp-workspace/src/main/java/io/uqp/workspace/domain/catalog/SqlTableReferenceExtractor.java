package io.uqp.workspace.domain.catalog;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic SQL table-reference extractor for automatic lineage and co-join insights.
 *
 * <p>Strips SQL comments and string literals, recognizes CTE aliases so temporary WITH names are never
 * mistaken for physical tables, and separates read references ({@code FROM}, {@code JOIN}, {@code USING})
 * from write targets ({@code INSERT INTO/OVERWRITE}, {@code MERGE INTO}, {@code CREATE [OR REPLACE] TABLE},
 * {@code ALTER TABLE}, {@code UPDATE}, {@code DELETE FROM}).
 */
public final class SqlTableReferenceExtractor
{
    public record References(Set<String> reads, Set<String> writes) {}

    private static final String IDENT = "(?:\"[^\"]+\"|`[^`]+`|[A-Za-z_][A-Za-z0-9_$]*)";
    private static final String QUALIFIED = IDENT + "(?:\\s*\\.\\s*" + IDENT + "){0,2}";

    private static final Pattern CTE_HEAD = Pattern.compile(
            "(?i)\\bWITH\\s+(?:RECURSIVE\\s+)?(" + IDENT + ")\\s*(?:\\([^)]*\\))?\\s+AS\\s*\\(");
    private static final Pattern CTE_NEXT = Pattern.compile(
            "(?i)\\)\\s*,\\s*(" + IDENT + ")\\s*(?:\\([^)]*\\))?\\s+AS\\s*\\(");

    private static final Pattern WRITE_TARGET = Pattern.compile(
            "(?i)\\b(?:INSERT\\s+(?:INTO|OVERWRITE)(?:\\s+TABLE)?|MERGE\\s+INTO|CREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:TEMP(?:ORARY)?\\s+)?(?:EXTERNAL\\s+)?(?:TABLE|VIEW|MATERIALIZED\\s+VIEW)(?:\\s+IF\\s+NOT\\s+EXISTS)?|ALTER\\s+(?:TABLE|VIEW)(?:\\s+IF\\s+EXISTS)?|DROP\\s+(?:TABLE|VIEW)(?:\\s+IF\\s+EXISTS)?|TRUNCATE\\s+TABLE|UPDATE|DELETE\\s+FROM)\\s+(" + QUALIFIED + ")");

    private static final Pattern READ_TARGET = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN)\\s+(" + QUALIFIED + ")");

    private static final Set<String> KEYWORDS = Set.of(
            "select", "where", "group", "order", "limit", "union", "values", "unnest", "lateral", "table", "dual", "set", "on", "using");

    private SqlTableReferenceExtractor() {}

    public static References extract(String sql, String defaultCatalog, String defaultSchema)
    {
        if (sql == null || sql.isBlank()) {
            return new References(Set.of(), Set.of());
        }
        String cleaned = stripCommentsAndStrings(sql);
        Set<String> ctes = extractCtes(cleaned);

        Set<String> writes = new LinkedHashSet<>();
        Matcher wm = WRITE_TARGET.matcher(cleaned);
        while (wm.find()) {
            String norm = normalizeTable(wm.group(1), defaultCatalog, defaultSchema, ctes);
            if (norm != null) {
                writes.add(norm);
            }
        }

        Set<String> reads = new LinkedHashSet<>();
        Matcher rm = READ_TARGET.matcher(cleaned);
        while (rm.find()) {
            // Skip DELETE FROM target (already recorded in writes)
            int start = rm.start();
            String prefix = cleaned.substring(Math.max(0, start - 16), start).toUpperCase(Locale.ROOT).trim();
            if (prefix.endsWith("DELETE")) {
                continue;
            }
            String norm = normalizeTable(rm.group(1), defaultCatalog, defaultSchema, ctes);
            if (norm != null) {
                reads.add(norm);
            }
        }

        return new References(Set.copyOf(reads), Set.copyOf(writes));
    }

    /** Matches a candidate normalized FQN against a target (catalog, schema, table), supporting 2- or 3-part forms. */
    public static boolean matchesTable(String candidate, String targetCatalog, String targetSchema, String targetTable)
    {
        if (candidate == null || candidate.isBlank() || targetTable == null || targetTable.isBlank()) {
            return false;
        }
        String c = candidate.toLowerCase(Locale.ROOT);
        String cat = targetCatalog == null ? "" : targetCatalog.trim().toLowerCase(Locale.ROOT);
        String sch = targetSchema == null ? "" : targetSchema.trim().toLowerCase(Locale.ROOT);
        String tbl = targetTable.trim().toLowerCase(Locale.ROOT);
        if (!cat.isEmpty() && !sch.isEmpty() && c.equals(cat + "." + sch + "." + tbl)) {
            return true;
        }
        if (!sch.isEmpty() && c.equals(sch + "." + tbl)) {
            return true;
        }
        return c.endsWith("." + sch + "." + tbl);
    }

    static String stripCommentsAndStrings(String sql)
    {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char ch = sql.charAt(i);
            if (ch == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                out.append(' ');
            }
            else if (ch == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(n, i + 2);
                out.append(' ');
            }
            else if (ch == '\'') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '\'' && i + 1 < n && sql.charAt(i + 1) == '\'') {
                        i += 2;
                    }
                    else if (sql.charAt(i) == '\'') {
                        i++;
                        break;
                    }
                    else {
                        i++;
                    }
                }
                out.append(" '' ");
            }
            else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static Set<String> extractCtes(String cleaned)
    {
        Set<String> ctes = new LinkedHashSet<>();
        Matcher m1 = CTE_HEAD.matcher(cleaned);
        while (m1.find()) {
            ctes.add(unquote(m1.group(1)).toLowerCase(Locale.ROOT));
        }
        Matcher m2 = CTE_NEXT.matcher(cleaned);
        while (m2.find()) {
            ctes.add(unquote(m2.group(1)).toLowerCase(Locale.ROOT));
        }
        return ctes;
    }

    private static String normalizeTable(String raw, String defaultCatalog, String defaultSchema, Set<String> ctes)
    {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.split("\\.");
        if (parts.length == 0 || parts.length > 3) {
            return null;
        }
        String[] clean = new String[parts.length];
        for (int i = 0; i < parts.length; i++) {
            clean[i] = unquote(parts[i].trim());
            if (clean[i].isEmpty()) {
                return null;
            }
        }
        if (clean.length == 1) {
            String lower = clean[0].toLowerCase(Locale.ROOT);
            if (KEYWORDS.contains(lower) || ctes.contains(lower)) {
                return null;
            }
            if (defaultCatalog != null && !defaultCatalog.isBlank() && defaultSchema != null && !defaultSchema.isBlank()) {
                return (defaultCatalog.trim() + "." + defaultSchema.trim() + "." + clean[0]).toLowerCase(Locale.ROOT);
            }
            if (defaultSchema != null && !defaultSchema.isBlank()) {
                return (defaultSchema.trim() + "." + clean[0]).toLowerCase(Locale.ROOT);
            }
            return null;
        }
        if (clean.length == 2) {
            String first = clean[0].toLowerCase(Locale.ROOT);
            if (KEYWORDS.contains(first) || KEYWORDS.contains(clean[1].toLowerCase(Locale.ROOT))) {
                return null;
            }
            if (defaultCatalog != null && !defaultCatalog.isBlank()) {
                return (defaultCatalog.trim() + "." + clean[0] + "." + clean[1]).toLowerCase(Locale.ROOT);
            }
            return (clean[0] + "." + clean[1]).toLowerCase(Locale.ROOT);
        }
        return (clean[0] + "." + clean[1] + "." + clean[2]).toLowerCase(Locale.ROOT);
    }

    private static String unquote(String ident)
    {
        if (ident.length() >= 2 && ((ident.startsWith("\"") && ident.endsWith("\"")) || (ident.startsWith("`") && ident.endsWith("`")))) {
            return ident.substring(1, ident.length() - 1).replace("\"\"", "\"").trim();
        }
        return ident.trim();
    }
}
