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

import io.trino.sql.parser.ParsingException;
import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.Call;
import io.trino.sql.tree.CreateTable;
import io.trino.sql.tree.CreateTableAsSelect;
import io.trino.sql.tree.CreateView;
import io.trino.sql.tree.DefaultTraversalVisitor;
import io.trino.sql.tree.Delete;
import io.trino.sql.tree.DropTable;
import io.trino.sql.tree.DropView;
import io.trino.sql.tree.Explain;
import io.trino.sql.tree.ExplainAnalyze;
import io.trino.sql.tree.Insert;
import io.trino.sql.tree.LikeClause;
import io.trino.sql.tree.Merge;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.Property;
import io.trino.sql.tree.QualifiedName;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.ResetSession;
import io.trino.sql.tree.SessionProperty;
import io.trino.sql.tree.SetPath;
import io.trino.sql.tree.SetSession;
import io.trino.sql.tree.ShowCatalogs;
import io.trino.sql.tree.ShowColumns;
import io.trino.sql.tree.ShowCreate;
import io.trino.sql.tree.ShowSchemas;
import io.trino.sql.tree.ShowTables;
import io.trino.sql.tree.Statement;
import io.trino.sql.tree.Table;
import io.trino.sql.tree.TableFunctionInvocation;
import io.trino.sql.tree.TruncateTable;
import io.trino.sql.tree.Update;
import io.trino.sql.tree.Use;
import io.trino.sql.tree.With;
import io.trino.sql.tree.WithQuery;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Single-pass scope-aware Trino 484 SQL AST analyzer for table permission checks and direct-response statements.
 */
public final class TrinoSqlAnalyzer
{
    private static final SqlParser PARSER = new SqlParser();
    // Table properties that point a new table at existing files (Hive external_location; Iceberg and Delta location)
    private static final Set<String> LOCATION_PROPERTIES = Set.of("location", "external_location");

    public record RawTableRef(String catalog, String schema, String table, boolean write) {}

    /**
     * {@code SHOW CATALOGS [LIKE pattern [ESCAPE escape]]}; the pattern is null without LIKE.
     */
    public record ShowCatalogsInfo(String likePattern, String escape)
    {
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
            List<RawTableRef> tables) {}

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

    public static AnalysisResult analyze(String sql, String sessionCatalog, String sessionSchema)
    {
        if (sql == null || sql.isBlank()) {
            return err("SYNTAX_ERROR", "SQL 为空");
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
        if (stmt instanceof ShowSchemas || stmt instanceof ShowTables || stmt instanceof ShowColumns || stmt instanceof ShowCreate) {
            return new AnalysisResult(true, null, null, stmt.getClass().getSimpleName().toUpperCase(Locale.ENGLISH), true, true, null, null, List.of());
        }
        if (stmt instanceof Call || stmt instanceof SetPath) {
            return err("UNSUPPORTED_STATEMENT", "网关不支持 " + stmt.getClass().getSimpleName() + " 语句");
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
                case Delete del -> writeTarget = del.getTable().getName();
                case Update upd -> writeTarget = upd.getTable().getName();
                // The target may be aliased (MERGE INTO t AS x ...); getTargetTable unwraps the alias
                case Merge mrg -> writeTarget = mrg.getTargetTable().getName();
                case TruncateTable tt -> writeTarget = tt.getTableName();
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
            return err("UNSUPPORTED_STATEMENT", "建表不能指定存储位置（location / external_location）：新表会直接读写这个位置上已有的数据");
        }

        ScopeVisitor visitor = new ScopeVisitor(sessionCatalog, sessionSchema);
        if (writeTarget != null) {
            visitor.recordName(writeTarget, true);
        }
        visitor.process(target, null);
        if (visitor.errorCode != null) {
            return err(visitor.errorCode, visitor.errorMessage);
        }

        boolean allProbes = !visitor.tables.isEmpty() && visitor.tables.stream().allMatch(TrinoSqlAnalyzer::isSchemaProbe);
        return new AnalysisResult(true, null, null, stmtType, readOnly, allProbes, null, null, List.copyOf(visitor.tables));
    }

    private static boolean setsLocation(List<Property> properties)
    {
        return properties.stream().anyMatch(p -> LOCATION_PROPERTIES.contains(p.getName().getValue().toLowerCase(Locale.ENGLISH)));
    }

    private static AnalysisResult err(String code, String msg)
    {
        return new AnalysisResult(false, code, msg, "UNKNOWN", false, false, null, null, List.of());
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
            extends DefaultTraversalVisitor<Void>
    {
        private final String sessionCatalog;
        private final String sessionSchema;
        private final Deque<Set<String>> cteScopes = new ArrayDeque<>();
        private final List<RawTableRef> tables = new ArrayList<>();
        private String errorCode;
        private String errorMessage;

        ScopeVisitor(String sessionCatalog, String sessionSchema)
        {
            this.sessionCatalog = sessionCatalog;
            this.sessionSchema = sessionSchema;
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
                Set<String> currentScope = new HashSet<>();
                cteScopes.push(currentScope);
                try {
                    for (WithQuery wq : with.getQueries()) {
                        String cteName = wq.getName().getValue().toLowerCase(Locale.ENGLISH);
                        if (with.isRecursive()) {
                            currentScope.add(cteName);
                            process(wq.getQuery(), null);
                        }
                        else {
                            process(wq.getQuery(), null);
                            currentScope.add(cteName);
                        }
                    }
                    node.getSessionProperties().forEach(p -> process(p.getValue(), null));
                    process(node.getQueryBody(), null);
                    node.getOrderBy().ifPresent(ob -> process(ob, null));
                    node.getOffset().ifPresent(of -> process(of, null));
                    node.getLimit().ifPresent(lm -> process(lm, null));
                }
                finally {
                    cteScopes.pop();
                }
                return null;
            }
            return super.visitQuery(node, null);
        }

        @Override
        protected Void visitTable(Table node, Void context)
        {
            QualifiedName qn = node.getName();
            if (qn.getParts().size() == 1 && isInCteScope(qn.getParts().getFirst())) {
                return null;
            }
            recordName(qn, false);
            return null;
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
            return null;
        }

        @Override
        protected Void visitTableFunctionInvocation(TableFunctionInvocation node, Void context)
        {
            fail("UNSUPPORTED_STATEMENT", "网关不支持表函数");
            return null;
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
