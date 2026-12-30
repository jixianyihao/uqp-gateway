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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.annotations.VisibleForTesting;
import io.trino.sql.parser.ParsingException;
import io.trino.sql.parser.SqlParser;
import jakarta.annotation.Nullable;
import io.trino.sql.tree.AddColumn;
import io.trino.sql.tree.AstVisitor;
import io.trino.sql.tree.Call;
import io.trino.sql.tree.CallArgument;
import io.trino.sql.tree.Comment;
import io.trino.sql.tree.CreateBranch;
import io.trino.sql.tree.CreateTable;
import io.trino.sql.tree.CreateTableAsSelect;
import io.trino.sql.tree.CreateView;
import io.trino.sql.tree.Delete;
import io.trino.sql.tree.DescribeInput;
import io.trino.sql.tree.DescribeOutput;
import io.trino.sql.tree.DropBranch;
import io.trino.sql.tree.DropColumn;
import io.trino.sql.tree.DropTable;
import io.trino.sql.tree.DropView;
import io.trino.sql.tree.Explain;
import io.trino.sql.tree.ExplainAnalyze;
import io.trino.sql.tree.FastForwardBranch;
import io.trino.sql.tree.FunctionCall;
import io.trino.sql.tree.Identifier;
import io.trino.sql.tree.Insert;
import io.trino.sql.tree.Join;
import io.trino.sql.tree.LambdaExpression;
import io.trino.sql.tree.LikeClause;
import io.trino.sql.tree.Merge;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.PatternRecognitionRelation;
import io.trino.sql.tree.Property;
import io.trino.sql.tree.QualifiedName;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.RenameColumn;
import io.trino.sql.tree.RenameTable;
import io.trino.sql.tree.ResetSession;
import io.trino.sql.tree.SessionProperty;
import io.trino.sql.tree.SetColumnType;
import io.trino.sql.tree.SetPath;
import io.trino.sql.tree.SetProperties;
import io.trino.sql.tree.SetSession;
import io.trino.sql.tree.ShowBranches;
import io.trino.sql.tree.ShowCatalogs;
import io.trino.sql.tree.ShowColumns;
import io.trino.sql.tree.ShowCreate;
import io.trino.sql.tree.ShowFunctions;
import io.trino.sql.tree.ShowGrants;
import io.trino.sql.tree.ShowRoleGrants;
import io.trino.sql.tree.ShowRoles;
import io.trino.sql.tree.ShowSchemas;
import io.trino.sql.tree.ShowSession;
import io.trino.sql.tree.ShowStats;
import io.trino.sql.tree.ShowTables;
import io.trino.sql.tree.Statement;
import io.trino.sql.tree.StringLiteral;
import io.trino.sql.tree.Table;
import io.trino.sql.tree.TableExecute;
import io.trino.sql.tree.TableFunctionInvocation;
import io.trino.sql.tree.TruncateTable;
import io.trino.sql.tree.Union;
import io.trino.sql.tree.Unnest;
import io.trino.sql.tree.Update;
import io.trino.sql.tree.Use;
import io.trino.sql.tree.With;
import io.trino.sql.tree.WithQuery;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Single-pass scope-aware Trino 484 SQL AST analyzer for table permission checks and direct-response statements.
 */
public final class TrinoSqlAnalyzer
{
    private static final SqlParser PARSER = new SqlParser();
    static final int MAX_NESTING_DEPTH = 1000;
    private static final int DEFAULT_CACHE_MAX_SQL_CHARS = 65_536;
    private static final Cache<String, AnalysisResult> PARSE_CACHE = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .build();
    private static final AtomicLong PARSE_INVOCATIONS = new AtomicLong();
    // Table properties that point a table at arbitrary storage paths (Hive/Iceberg/Delta)
    private static final Set<String> LOCATION_PROPERTIES = Set.of(
            "location",
            "external_location",
            "write.data.path",
            "write.metadata.path",
            "write.folder-storage.path",
            "write.object-storage.path");
    private static final Set<String> ALLOWED_TABLE_EXECUTE_PROCS = Set.of(
            "optimize",
            "optimize_manifests",
            "expire_snapshots",
            "remove_orphan_files");
    private static final Set<String> ALLOWED_ICEBERG_SYSTEM_CALLS = Set.of(
            "rollback_to_snapshot",
            "set_current_snapshot");

    public record RawTableRef(String catalog, String schema, String table, boolean write) {}

    /**
     * {@code SHOW CATALOGS [LIKE pattern [ESCAPE escape]]}; the pattern is null without LIKE.
     */
    public record ShowCatalogsInfo(String likePattern, String escape)
    {
        public Predicate<String> matcher()
        {
            if (likePattern == null) {
                return _ -> true;
            }
            Pattern compiled = likeToRegex(likePattern, escape);
            return catalog -> compiled.matcher(catalog).matches();
        }

        public boolean matches(String catalog)
        {
            return likePattern == null || likeToRegex(likePattern, escape).matcher(catalog).matches();
        }
    }

    public record AnalysisResult(
            boolean ok,
            String errorCode,
            String errorMessage,
            String statementType,
            boolean readOnly,
            boolean bypassSlotAndAuthz,
            UseInfo useInfo,
            ShowCatalogsInfo showCatalogs,
            List<RawTableRef> tables,
            List<String> targetCatalogs,
            boolean trivialLiteralQuery)
    {
        public AnalysisResult
        {
            tables = tables == null ? List.of() : List.copyOf(tables);
            targetCatalogs = targetCatalogs == null ? List.of() : List.copyOf(targetCatalogs);
        }

        public AnalysisResult(
                boolean ok,
                String errorCode,
                String errorMessage,
                String statementType,
                boolean readOnly,
                boolean bypassSlotAndAuthz,
                UseInfo useInfo,
                ShowCatalogsInfo showCatalogs,
                List<RawTableRef> tables)
        {
            this(ok, errorCode, errorMessage, statementType, readOnly, bypassSlotAndAuthz, useInfo, showCatalogs, tables, List.of(), false);
        }
    }

    public record UseInfo(String catalog, String schema) {}

    private TrinoSqlAnalyzer() {}

    /**
     * Schema-structure tables that need no table permission (HLD 5.4): {@code information_schema} of any catalog, and
     * Trino's {@code system.jdbc} and {@code system.metadata}, which JDBC metadata calls read.
     */
    public static boolean isSchemaProbe(RawTableRef ref)
    {
        if (ref.write()) {
            return false;
        }
        String schema = ref.schema().toLowerCase(Locale.ENGLISH);
        return "information_schema".equals(schema)
                || ("system".equalsIgnoreCase(ref.catalog()) && ("jdbc".equals(schema) || "metadata".equals(schema)));
    }

    /**
     * Fast comment-aware lexical pre-check: returns {@code true} only when the statement could be a local
     * {@code USE ...} or {@code SHOW CATALOGS ...} command handled directly by the analytic gateway.
     * Avoids invoking Trino's ANTLR4 parser before datasource resolution for normal Spark/DB queries.
     */
    public static boolean couldBeLocalUseOrShowCatalogs(@Nullable String sql)
    {
        if (sql == null) {
            return false;
        }
        int len = sql.length();
        int i = skipWhitespaceAndSqlComments(sql, 0, len);
        if (i < 0 || i >= len) {
            return false;
        }
        int w1End = scanWordEnd(sql, i, len);
        int w1Len = w1End - i;
        if (w1Len == 3 && sql.regionMatches(true, i, "USE", 0, 3)) {
            return true;
        }
        if (w1Len == 4 && sql.regionMatches(true, i, "SHOW", 0, 4)) {
            int j = skipWhitespaceAndSqlComments(sql, w1End, len);
            if (j < 0 || j >= len) {
                return false;
            }
            int w2End = scanWordEnd(sql, j, len);
            return (w2End - j) == 8 && sql.regionMatches(true, j, "CATALOGS", 0, 8);
        }
        return false;
    }

    /**
     * Fast pre-check for Trino JDBC metadata probes ({@code system.jdbc.*} / {@code system.metadata.*}) issued
     * while the session is pointed at a Spark or DB datasource.
     */
    public static boolean couldBeSystemProbe(@Nullable String sql, @Nullable String sessionCatalog)
    {
        if ("system".equalsIgnoreCase(sessionCatalog)) {
            return true;
        }
        return sql != null && containsIgnoreCaseAscii(sql, "system");
    }

    private static int skipWhitespaceAndSqlComments(String sql, int start, int len)
    {
        int i = start;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            }
            else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            }
            else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                if (i + 1 >= len) {
                    return -1;
                }
                i += 2;
            }
            else {
                break;
            }
        }
        return i;
    }

    private static int scanWordEnd(String sql, int start, int len)
    {
        int i = start;
        while (i < len) {
            char c = sql.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                i++;
            }
            else {
                break;
            }
        }
        return i;
    }

    private static boolean containsIgnoreCaseAscii(String haystack, String needleLower)
    {
        int nLen = needleLower.length();
        int max = haystack.length() - nLen;
        if (max < 0) {
            return false;
        }
        char firstLower = needleLower.charAt(0);
        char firstUpper = (char) (firstLower - 32);
        for (int i = 0; i <= max; i++) {
            char c = haystack.charAt(i);
            if ((c == firstLower || c == firstUpper) && haystack.regionMatches(true, i, needleLower, 0, nLen)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Cached variant of {@link #analyze(String, String, String)} bounded by {@code maxCacheSqlChars}.
     * Reuses a precomputed {@code sqlHash} when the caller already hashed the SQL for audit.
     */
    public static AnalysisResult analyzeCached(
            String sql,
            @Nullable String sessionCatalog,
            @Nullable String sessionSchema,
            @Nullable String sqlHash,
            int maxCacheSqlChars)
    {
        if (sql == null || sql.isBlank() || maxCacheSqlChars <= 0 || sql.length() > maxCacheSqlChars) {
            return analyze(sql, sessionCatalog, sessionSchema);
        }
        String hash = (sqlHash != null && !sqlHash.isEmpty()) ? sqlHash : sha256(sql);
        String key = (sessionCatalog == null ? "\1" : sessionCatalog) + "\0"
                + (sessionSchema == null ? "\1" : sessionSchema) + "\0"
                + hash;
        AnalysisResult cached = PARSE_CACHE.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        AnalysisResult result = analyze(sql, sessionCatalog, sessionSchema);
        PARSE_CACHE.put(key, result);
        return result;
    }

    public static AnalysisResult analyzeCached(String sql, @Nullable String sessionCatalog, @Nullable String sessionSchema, @Nullable String sqlHash)
    {
        return analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, DEFAULT_CACHE_MAX_SQL_CHARS);
    }

    @VisibleForTesting
    public static long parseInvocationCountForTesting()
    {
        return PARSE_INVOCATIONS.get();
    }

    @VisibleForTesting
    public static void clearCacheForTesting()
    {
        PARSE_CACHE.invalidateAll();
    }

    public static AnalysisResult analyze(String sql, String sessionCatalog, String sessionSchema)
    {
        PARSE_INVOCATIONS.incrementAndGet();
        if (sql == null || sql.isBlank()) {
            return err("SYNTAX_ERROR", "SQL 为空");
        }
        if (exceedsMaxNestingDepth(sql, MAX_NESTING_DEPTH)) {
            return err("PARSE_INCOMPLETE", "SQL 嵌套层级超过上限（" + MAX_NESTING_DEPTH + "）");
        }
        Statement stmt;
        try {
            stmt = PARSER.createStatement(sql);
        }
        catch (ParsingException e) {
            return err("SYNTAX_ERROR", "SQL 语法错误：" + e.getMessage());
        }
        catch (RuntimeException | StackOverflowError e) {
            return err("PARSE_INCOMPLETE", "无法完整解析这条 SQL：" + e.getMessage());
        }

        if (stmt instanceof Use use) {
            String cat = use.getCatalog().map(id -> id.getValue()).orElse(sessionCatalog);
            String sch = use.getSchema().getValue();
            return new AnalysisResult(true, null, null, "USE", true, true, new UseInfo(cat, sch), null, List.of());
        }
        if (stmt instanceof ShowCatalogs show) {
            ShowCatalogsInfo info = new ShowCatalogsInfo(show.getLikePattern().orElse(null), show.getEscape().orElse(null));
            return new AnalysisResult(true, null, null, "SHOW_CATALOGS", true, true, null, info, List.of());
        }
        if (stmt instanceof SetSession set) {
            String name = String.join(".", set.getName().getParts());
            if (SessionProperties.isForbidden(name)) {
                return err("SESSION_PROPERTY_DENIED", "不允许设置会话属性 " + name + "，单查询上限由资源组决定");
            }
            return new AnalysisResult(true, null, null, "SET_SESSION", true, true, null, null, List.of());
        }
        if (stmt instanceof ResetSession) {
            // Clears a client-side value; Trino answers with X-Trino-Clear-Session
            return new AnalysisResult(true, null, null, "RESET_SESSION", true, true, null, null, List.of());
        }
        // Statistics can include bounds derived from real data. Walk subqueries just as for SELECT.
        if (stmt instanceof ShowStats stats) {
            ScopeVisitor visitor = new ScopeVisitor(sessionCatalog, sessionSchema, null);
            visitor.process(stats.getRelation(), null);
            if (visitor.errorCode != null) {
                return err(visitor.errorCode, visitor.errorMessage);
            }
            return new AnalysisResult(true, null, null, "SHOWSTATS", true, false, null, null, List.copyOf(visitor.tables));
        }
        // DESCRIBE OUTPUT (<query>) executes query analysis over real tables; walk inline query children.
        if (stmt instanceof DescribeOutput desc && !desc.getChildren().isEmpty()) {
            ScopeVisitor visitor = new ScopeVisitor(sessionCatalog, sessionSchema, null);
            for (Node child : desc.getChildren()) {
                visitor.process(child, null);
            }
            if (visitor.errorCode != null) {
                return err(visitor.errorCode, visitor.errorMessage);
            }
            return new AnalysisResult(true, null, null, "DESCRIBEOUTPUT", true, false, null, null, List.copyOf(visitor.tables), List.of(), false);
        }
        // Structural metadata browsing (SHOW / DESCRIBE) retains the existing discovery rules.
        if (stmt instanceof ShowCreate
                || stmt instanceof ShowColumns
                || stmt instanceof ShowSchemas
                || stmt instanceof ShowTables
                || stmt instanceof ShowFunctions
                || stmt instanceof ShowSession
                || stmt instanceof ShowBranches
                || stmt instanceof ShowGrants
                || stmt instanceof ShowRoles
                || stmt instanceof ShowRoleGrants
                || stmt instanceof DescribeInput
                || stmt instanceof DescribeOutput) {
            return new AnalysisResult(true, null, null, stmt.getClass().getSimpleName().toUpperCase(Locale.ENGLISH), true, true, null, null, List.of(), List.of(), false);
        }
        if (stmt instanceof SetPath) {
            return err("UNSUPPORTED_STATEMENT", "网关不支持 SetPath 语句");
        }
        if (stmt instanceof Call call) {
            QualifiedName callTarget = extractAllowedSystemCallTarget(call);
            if (callTarget == null) {
                return err("UNSUPPORTED_STATEMENT", "网关仅支持受控的 Iceberg 快照回滚过程（rollback_to_snapshot / set_current_snapshot），不支持 " + call.getName());
            }
            ScopeVisitor callVisitor = new ScopeVisitor(sessionCatalog, sessionSchema);
            callVisitor.recordName(callTarget, true);
            if (callVisitor.errorCode != null) {
                return err(callVisitor.errorCode, callVisitor.errorMessage);
            }
            return new AnalysisResult(true, null, null, "CALL", false, false, null, null, List.copyOf(callVisitor.tables), List.of(), false);
        }

        // EXPLAIN ANALYZE runs the statement, so both forms are checked as the statement itself
        Statement target = stmt;
        if (stmt instanceof Explain ex) {
            target = ex.getStatement();
        }
        else if (stmt instanceof ExplainAnalyze ea) {
            target = ea.getStatement();
        }

        QualifiedName writeTarget;
        QualifiedName extraWriteTarget = null;
        Table ignoredWriteTargetNode = null;
        List<Property> properties = List.of();
        try {
            switch (target) {
                case Query _ -> writeTarget = null;
                case Insert ins -> writeTarget = ins.getTarget();
                case CreateTableAsSelect ctas -> {
                    writeTarget = ctas.getName();
                    properties = ctas.getProperties();
                }
                case CreateTable ct -> {
                    writeTarget = ct.getName();
                    properties = ct.getProperties();
                }
                case CreateView cv -> writeTarget = cv.getName();
                case DropTable dt -> writeTarget = dt.getTableName();
                case DropView dv -> writeTarget = dv.getName();
                case Delete del -> {
                    writeTarget = del.getTable().getName();
                    ignoredWriteTargetNode = del.getTable();
                }
                case Update upd -> writeTarget = upd.getTable().getName();
                // The target may be aliased (MERGE INTO t AS x ...); getTargetTable unwraps the alias
                case Merge mrg -> {
                    writeTarget = mrg.getTargetTable().getName();
                    ignoredWriteTargetNode = mrg.getTargetTable();
                }
                case TruncateTable tt -> writeTarget = tt.getTableName();
                case AddColumn ac -> writeTarget = ac.getName();
                case DropColumn dc -> writeTarget = dc.getTable();
                case RenameColumn rc -> writeTarget = rc.getTable();
                case SetColumnType sct -> writeTarget = sct.getTableName();
                case RenameTable rt -> {
                    writeTarget = rt.getSource();
                    extraWriteTarget = rt.getTarget();
                }
                case Comment cm -> {
                    if (cm.getType() == Comment.Type.TABLE) {
                        writeTarget = cm.getName();
                    }
                    else if (cm.getType() == Comment.Type.COLUMN) {
                        List<Identifier> origParts = cm.getName().getOriginalParts();
                        if (origParts.size() < 2) {
                            return err("PARSE_INCOMPLETE", "无法确定 COMMENT ON COLUMN 对应的目标表");
                        }
                        writeTarget = QualifiedName.of(origParts.subList(0, origParts.size() - 1));
                    }
                    else {
                        return err("UNSUPPORTED_STATEMENT", "网关仅支持表和列的 COMMENT 语句");
                    }
                }
                case SetProperties sp -> {
                    if (sp.getType() != SetProperties.Type.TABLE) {
                        return err("UNSUPPORTED_STATEMENT", "网关仅支持表级别的 SET PROPERTIES");
                    }
                    writeTarget = sp.getName();
                    properties = sp.getProperties();
                }
                case TableExecute te -> {
                    String proc = te.getProcedureName().getValue().toLowerCase(Locale.ENGLISH);
                    if (!ALLOWED_TABLE_EXECUTE_PROCS.contains(proc)) {
                        return err("UNSUPPORTED_STATEMENT", "网关不支持表维护过程：" + te.getProcedureName().getValue());
                    }
                    writeTarget = te.getTable().getName();
                }
                case CreateBranch cb -> {
                    writeTarget = cb.getTableName();
                    properties = cb.getProperties();
                }
                case DropBranch db -> writeTarget = db.getTableName();
                case FastForwardBranch ffb -> writeTarget = ffb.getTableName();
                default -> {
                    return err("UNSUPPORTED_STATEMENT", "网关不支持这类语句：" + target.getClass().getSimpleName().toUpperCase(Locale.ENGLISH));
                }
            }
        }
        catch (RuntimeException e) {
            writeTarget = null;
        }
        boolean readOnly = target instanceof Query;
        String stmtType = readOnly ? "SELECT" : target.getClass().getSimpleName().toUpperCase(Locale.ENGLISH);
        if (!readOnly && writeTarget == null) {
            // Fail closed: a write whose target is unknown cannot be authorized
            return err("PARSE_INCOMPLETE", "无法确定这条写语句的目标表");
        }
        if (setsLocation(properties)) {
            return err("UNSUPPORTED_STATEMENT", "表变更不能指定或修改存储路径属性（location / external_location / write.*.path）");
        }

        ScopeVisitor visitor = new ScopeVisitor(sessionCatalog, sessionSchema, ignoredWriteTargetNode);
        if (writeTarget != null) {
            visitor.recordName(writeTarget, true);
        }
        if (extraWriteTarget != null) {
            visitor.recordName(extraWriteTarget, true);
        }
        visitor.process(target, null);
        if (visitor.errorCode != null) {
            return err(visitor.errorCode, visitor.errorMessage);
        }

        boolean allProbes = !visitor.tables.isEmpty() && visitor.tables.stream().allMatch(TrinoSqlAnalyzer::isSchemaProbe);
        boolean trivialLiteralQuery = readOnly && visitor.tables.isEmpty() && !visitor.nonTrivialCompute;
        return new AnalysisResult(true, null, null, stmtType, readOnly, allProbes, null, null, List.copyOf(visitor.tables), List.of(), trivialLiteralQuery);
    }

    /**
     * Linear-time lexical nesting depth check before invoking ANTLR4 to prevent CPU/OOM/StackOverflow DoS.
     * Skips SQL single-quoted strings, double-quoted identifiers, {@code --} line comments, and {@code /* *\/} block comments.
     */
    static boolean exceedsMaxNestingDepth(String sql, int maxDepth)
    {
        int len = sql.length();
        int depth = 0;
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i++;
                    }
                    else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (inDoubleQuote) {
                if (c == '"') {
                    if (i + 1 < len && sql.charAt(i + 1) == '"') {
                        i++;
                    }
                    else {
                        inDoubleQuote = false;
                    }
                }
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                if (i + 1 < len) {
                    i++;
                }
                else {
                    break;
                }
                continue;
            }
            switch (c) {
                case '\'' -> inSingleQuote = true;
                case '"' -> inDoubleQuote = true;
                case '(', '[', '{' -> {
                    depth++;
                    if (depth > maxDepth) {
                        return true;
                    }
                }
                case ')', ']', '}' -> {
                    if (depth > 0) {
                        depth--;
                    }
                }
                default -> {
                }
            }
        }
        return false;
    }

    private static boolean setsLocation(List<Property> properties)
    {
        return properties.stream().anyMatch(p -> {
            String key = p.getName().getValue().toLowerCase(Locale.ENGLISH);
            return LOCATION_PROPERTIES.contains(key) || key.contains("location") || key.endsWith(".path");
        });
    }

    /**
     * Parses only whitelisted Iceberg snapshot rollback system procedures:
     * {@code CALL <catalog>.system.rollback_to_snapshot('schema', 'table', snapshot_id)}
     * (positional or named {@code schema => ..., table => ...}). Returns {@code null} on any ambiguity.
     */
    @Nullable
    private static QualifiedName extractAllowedSystemCallTarget(Call call)
    {
        List<String> nameParts = call.getName().getParts();
        if (nameParts.size() != 3 || !"system".equalsIgnoreCase(nameParts.get(1))) {
            return null;
        }
        String proc = nameParts.get(2).toLowerCase(Locale.ENGLISH);
        if (!ALLOWED_ICEBERG_SYSTEM_CALLS.contains(proc)) {
            return null;
        }
        String catalog = nameParts.get(0);
        String schema = null;
        String table = null;
        List<CallArgument> args = call.getArguments();
        boolean allPositional = args.stream().allMatch(a -> a.getName().isEmpty());
        if (allPositional && args.size() >= 2) {
            if (args.get(0).getValue() instanceof StringLiteral s0 && args.get(1).getValue() instanceof StringLiteral s1) {
                schema = s0.getValue().trim();
                table = s1.getValue().trim();
            }
        }
        else {
            for (CallArgument arg : args) {
                if (arg.getName().isEmpty() || !(arg.getValue() instanceof StringLiteral lit)) {
                    continue;
                }
                String argName = arg.getName().get().getValue().toLowerCase(Locale.ENGLISH);
                if ("schema".equals(argName) || "schema_name".equals(argName)) {
                    schema = lit.getValue().trim();
                }
                else if ("table".equals(argName) || "table_name".equals(argName)) {
                    table = lit.getValue().trim();
                }
            }
        }
        if (schema == null || schema.isEmpty() || table == null || table.isEmpty()) {
            return null;
        }
        return QualifiedName.of(catalog, schema, table);
    }

    private static AnalysisResult err(String code, String msg)
    {
        return new AnalysisResult(false, code, msg, "UNKNOWN", false, false, null, null, List.of());
    }

    private static String sha256(String s)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Pattern likeToRegex(String pattern, String escape)
    {
        Character escapeChar = escape == null || escape.isEmpty() ? null : escape.charAt(0);
        StringBuilder regex = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (escaped) {
                regex.append(Pattern.quote(String.valueOf(c)));
                escaped = false;
            }
            else if (escapeChar != null && c == escapeChar) {
                escaped = true;
            }
            else if (c == '%') {
                regex.append(".*");
            }
            else if (c == '_') {
                regex.append('.');
            }
            else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    private static final class ScopeVisitor
            extends AstVisitor<Void, Void>
    {
        private final String sessionCatalog;
        private final String sessionSchema;
        private final @Nullable Table ignoredWriteTargetNode;
        private final Deque<Set<String>> cteScopes = new ArrayDeque<>();
        private final List<RawTableRef> tables = new ArrayList<>();
        private boolean nonTrivialCompute;
        private String errorCode;
        private String errorMessage;

        ScopeVisitor(String sessionCatalog, String sessionSchema)
        {
            this(sessionCatalog, sessionSchema, null);
        }

        ScopeVisitor(String sessionCatalog, String sessionSchema, @Nullable Table ignoredWriteTargetNode)
        {
            this.sessionCatalog = sessionCatalog;
            this.sessionSchema = sessionSchema;
            this.ignoredWriteTargetNode = ignoredWriteTargetNode;
        }

        @Override
        protected Void visitNode(Node node, Void context)
        {
            for (Node child : node.getChildren()) {
                process(child, null);
            }
            return null;
        }

        @Override
        protected Void visitQuery(Query node, Void context)
        {
            // WITH SESSION values override the session for this query, including the gateway's per-query limits
            for (SessionProperty property : node.getSessionProperties()) {
                String name = String.join(".", property.getName().getParts());
                if (SessionProperties.isGatewayManaged(name)) {
                    fail("SESSION_PROPERTY_DENIED", "SQL 里不能设置会话属性 " + name + "，单查询上限由资源组决定");
                    return null;
                }
            }
            // Inline function bodies are not checked for the tables they read
            if (!node.getFunctions().isEmpty()) {
                fail("UNSUPPORTED_STATEMENT", "网关不支持在查询里定义函数（WITH FUNCTION）");
                return null;
            }
            if (node.getWith().isPresent()) {
                With with = node.getWith().get();
                if (with.isRecursive()) {
                    nonTrivialCompute = true;
                }
                Set<String> currentScope = new HashSet<>();
                cteScopes.push(currentScope);
                try {
                    for (WithQuery wq : with.getQueries()) {
                        String cteName = wq.getName().getValue().toLowerCase(Locale.ENGLISH);
                        Query cteQuery = wq.getQuery();
                        if (with.isRecursive() && cteQuery.getQueryBody() instanceof Union union && union.getRelations().size() >= 2) {
                            // Trino analyzes the anchor branch before binding the recursive CTE name in scope.
                            if (cteQuery.getWith().isPresent()) {
                                process(cteQuery.getWith().get(), null);
                            }
                            process(union.getRelations().getFirst(), null);
                            currentScope.add(cteName);
                            for (int ri = 1; ri < union.getRelations().size(); ri++) {
                                process(union.getRelations().get(ri), null);
                            }
                            for (Node child : cteQuery.getChildren()) {
                                if (!child.equals(union) && (cteQuery.getWith().isEmpty() || !child.equals(cteQuery.getWith().get()))) {
                                    process(child, null);
                                }
                            }
                        }
                        else {
                            process(cteQuery, null);
                            currentScope.add(cteName);
                        }
                    }
                    for (Node child : node.getChildren()) {
                        if (!child.equals(with)) {
                            process(child, null);
                        }
                    }
                }
                finally {
                    cteScopes.pop();
                }
                return null;
            }
            return visitNode(node, null);
        }

        @Override
        @SuppressWarnings("ReferenceEquality")
        protected Void visitTable(Table node, Void context)
        {
            if (node != ignoredWriteTargetNode) {
                QualifiedName qn = node.getName();
                if (!(qn.getParts().size() == 1 && isInCteScope(qn.getParts().getFirst()))) {
                    recordName(qn, false);
                }
            }
            // Always traverse Table children (e.g. QueryPeriod FOR TIMESTAMP AS OF <subquery>)
            return visitNode(node, null);
        }

        @Override
        protected Void visitLikeClause(LikeClause node, Void context)
        {
            // INCLUDING PROPERTIES copies the source's location, so the new table would write into the source's files
            if (node.getPropertiesOption().orElse(LikeClause.PropertiesOption.EXCLUDING) == LikeClause.PropertiesOption.INCLUDING) {
                fail("UNSUPPORTED_STATEMENT", "网关不支持 LIKE ... INCLUDING PROPERTIES，请去掉 INCLUDING PROPERTIES");
                return null;
            }
            // The source's columns are read
            recordName(node.getTableName(), false);
            return visitNode(node, null);
        }

        @Override
        protected Void visitTableFunctionInvocation(TableFunctionInvocation node, Void context)
        {
            fail("UNSUPPORTED_STATEMENT", "网关不支持表函数");
            return null;
        }

        @Override
        protected Void visitUnnest(Unnest node, Void context)
        {
            nonTrivialCompute = true;
            return visitNode(node, null);
        }

        @Override
        protected Void visitFunctionCall(FunctionCall node, Void context)
        {
            nonTrivialCompute = true;
            return visitNode(node, null);
        }

        @Override
        protected Void visitLambdaExpression(LambdaExpression node, Void context)
        {
            nonTrivialCompute = true;
            return visitNode(node, null);
        }

        @Override
        protected Void visitPatternRecognitionRelation(PatternRecognitionRelation node, Void context)
        {
            nonTrivialCompute = true;
            return visitNode(node, null);
        }

        @Override
        protected Void visitJoin(Join node, Void context)
        {
            nonTrivialCompute = true;
            return visitNode(node, null);
        }

        @Override
        public Void process(Node node, Void context)
        {
            if (errorCode != null) {
                return null;
            }
            return super.process(node, null);
        }

        void recordName(QualifiedName qn, boolean write)
        {
            List<String> parts = qn.getParts();
            String cat;
            String sch;
            String tbl;
            if (parts.size() == 3) {
                cat = parts.get(0);
                sch = parts.get(1);
                tbl = parts.get(2);
            }
            else if (parts.size() == 2) {
                cat = sessionCatalog;
                sch = parts.get(0);
                tbl = parts.get(1);
            }
            else if (parts.size() == 1) {
                cat = sessionCatalog;
                sch = sessionSchema;
                tbl = parts.get(0);
            }
            else {
                fail("PARSE_INCOMPLETE", "表名格式不对：" + qn);
                return;
            }

            if (cat == null || cat.isBlank() || sch == null || sch.isBlank()) {
                fail("PARSE_INCOMPLETE", "表 " + qn + " 没写全 catalog 和 schema，会话里也没有设置；请写成 catalog.schema.table，或先 USE catalog.schema");
                return;
            }
            if (tbl.contains("$")) {
                fail("METADATA_TABLE_DENIED", "不允许查询元数据表：" + tbl);
                return;
            }
            if ("system".equalsIgnoreCase(cat)
                    && !"metadata".equalsIgnoreCase(sch)
                    && !"jdbc".equalsIgnoreCase(sch)) {
                fail("SYSTEM_TABLE_DENIED", "不允许查询系统表：" + cat + "." + sch + "." + tbl);
                return;
            }
            tables.add(new RawTableRef(cat, sch, tbl, write));
        }

        private boolean isInCteScope(String name)
        {
            String lower = name.toLowerCase(Locale.ENGLISH);
            for (Set<String> scope : cteScopes) {
                if (scope.contains(lower)) {
                    return true;
                }
            }
            return false;
        }

        private void fail(String code, String msg)
        {
            if (this.errorCode == null) {
                this.errorCode = code;
                this.errorMessage = msg;
            }
        }
    }
}
