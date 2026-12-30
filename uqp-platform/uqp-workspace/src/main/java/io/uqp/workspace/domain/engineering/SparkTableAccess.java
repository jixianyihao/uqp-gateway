package io.uqp.workspace.domain.engineering;

import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.AddColumn;
import io.trino.sql.tree.Comment;
import io.trino.sql.tree.CreateBranch;
import io.trino.sql.tree.CreateTable;
import io.trino.sql.tree.CreateTableAsSelect;
import io.trino.sql.tree.Delete;
import io.trino.sql.tree.DropBranch;
import io.trino.sql.tree.DropColumn;
import io.trino.sql.tree.DropTable;
import io.trino.sql.tree.FastForwardBranch;
import io.trino.sql.tree.FunctionCall;
import io.trino.sql.tree.Identifier;
import io.trino.sql.tree.Insert;
import io.trino.sql.tree.LikeClause;
import io.trino.sql.tree.Merge;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.Property;
import io.trino.sql.tree.QualifiedName;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.RenameColumn;
import io.trino.sql.tree.RenameTable;
import io.trino.sql.tree.SetColumnType;
import io.trino.sql.tree.ShowColumns;
import io.trino.sql.tree.Statement;
import io.trino.sql.tree.Table;
import io.trino.sql.tree.TableFunctionInvocation;
import io.trino.sql.tree.TruncateTable;
import io.trino.sql.tree.Update;
import io.trino.sql.tree.With;
import io.trino.sql.tree.WithQuery;
import io.uqp.authorization.TableAuthorizer.Access;
import io.uqp.workspace.WorkspaceApiException;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Discovers per-table operations in the Spark Connect SQL subset that can be
 * analyzed statically. Never fall back to a partial list of recognized tables.
 */
final class SparkTableAccess
{
    static final String DEFAULT_CATALOG = "spark_catalog";
    private static final SqlParser PARSER = new SqlParser();
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*");
    private static final Pattern INSERT = Pattern.compile("(?i)^INSERT\\s+(?:INTO|OVERWRITE)\\s+(?:TABLE\\s+)?");
    private static final Pattern CTAS = Pattern.compile(
            "(?i)^(CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[a-z0-9_\".]+)\\s+USING\\s+(?:ICEBERG|PARQUET|ORC)\\s+AS\\s+");
    private static final Pattern SPARK_ICEBERG_DDL = Pattern.compile(
            "(?is)^ALTER\\s+TABLE\\s+([a-zA-Z0-9_\".]+)\\s+(?:ADD\\s+PARTITION\\s+FIELD|DROP\\s+PARTITION\\s+FIELD|REPLACE\\s+PARTITION\\s+FIELD|SET\\s+TBLPROPERTIES|UNSET\\s+TBLPROPERTIES|WRITE\\s+(?:LOCALLY\\s+)?ORDERED\\s+BY|WRITE\\s+DISTRIBUTED\\s+BY)\\b.*");
    private static final Pattern SPARK_CREATE_ICEBERG = Pattern.compile(
            "(?is)^CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-zA-Z0-9_\".]+)\\s*\\([^;]+\\)\\s+USING\\s+(?:ICEBERG|PARQUET|ORC)\\b(.*)$");
    private static final Pattern TRAILING_AS_QUERY = Pattern.compile("(?is)\\bAS\\s+((?:SELECT|WITH|VALUES)\\b.*)$");
    private static final Pattern SPARK_ICEBERG_CALL = Pattern.compile(
            "(?is)^CALL\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\.system\\.(rewrite_data_files|expire_snapshots|remove_orphan_files|rollback_to_snapshot|set_current_snapshot)\\s*\\(([^;]+)\\)$");
    private static final Pattern CALL_TABLE_ARG = Pattern.compile("(?i)\\btable\\s*=>\\s*'([a-zA-Z0-9_.]+)'");
    private static final Pattern FORBIDDEN_LOCATION_PROP = Pattern.compile(
            "(?is)(?:\\blocation\\b|\\bexternal_location\\b|write\\.[a-z0-9_.-]*path\\b|\\boptions\\s*\\([^)]*\\bpath\\b)");
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of("reflect", "try_reflect", "java_method", "identifier");

    private final Map<String, String> catalogPermissions;
    private final String schema;
    private final Set<Access> accesses = new LinkedHashSet<>();

    private SparkTableAccess(Map<String, String> catalogPermissions, String schema)
    {
        this.catalogPermissions = catalogPermissions;
        this.schema = schema;
    }

    static String schema(String raw)
    {
        String name = raw == null || raw.isBlank() ? "default" : raw.trim();
        if (!NAME.matcher(name).matches()) {
            throw unsupported();
        }
        return name.toLowerCase(Locale.ROOT);
    }

    static List<Access> analyze(String sql, String schema, Map<String, String> catalogPermissions, boolean readOnly)
    {
        try {
            SparkTableAccess visitor = new SparkTableAccess(catalogPermissions, schema(schema));
            String normalized = parserInput(sql);
            List<Access> icebergSpecial = tryAnalyzeSparkIcebergStatement(visitor, normalized, readOnly);
            if (icebergSpecial != null) {
                return icebergSpecial;
            }
            Statement statement = PARSER.createStatement(normalized);
            switch (statement) {
                case Query _ -> {}
                case ShowColumns show -> visitor.record(show.getTable(), false);
                case Insert insert -> visitor.record(insert.getTarget(), true);
                case CreateTableAsSelect create -> visitor.record(create.getName(), true);
                case CreateTable create -> visitor.record(create.getName(), true);
                case DropTable drop -> visitor.record(drop.getTableName(), true);
                case TruncateTable truncate -> visitor.record(truncate.getTableName(), true);
                case Delete delete -> visitor.record(delete.getTable().getName(), true);
                case Update update -> visitor.record(update.getTable().getName(), true);
                case Merge merge -> visitor.record(merge.getTargetTable().getName(), true);
                case AddColumn add -> visitor.record(add.getName(), true);
                case DropColumn drop -> visitor.record(drop.getTable(), true);
                case RenameColumn rename -> visitor.record(rename.getTable(), true);
                case SetColumnType setType -> visitor.record(setType.getTableName(), true);
                case RenameTable renameTable -> {
                    visitor.record(renameTable.getSource(), true);
                    visitor.record(renameTable.getTarget(), true);
                }
                case Comment comment -> {
                    if (comment.getType() == Comment.Type.TABLE) {
                        visitor.record(comment.getName(), true);
                    }
                    else if (comment.getType() == Comment.Type.COLUMN) {
                        List<Identifier> origParts = comment.getName().getOriginalParts();
                        if (origParts.size() < 2) {
                            throw unsupported();
                        }
                        visitor.record(QualifiedName.of(origParts.subList(0, origParts.size() - 1)), true);
                    }
                    else {
                        throw unsupported();
                    }
                }
                case CreateBranch branch -> visitor.record(branch.getTableName(), true);
                case DropBranch branch -> visitor.record(branch.getTableName(), true);
                case FastForwardBranch branch -> visitor.record(branch.getTableName(), true);
                default -> throw unsupported();
            }
            if (readOnly && visitor.accesses.stream().anyMatch(Access::write)) {
                throw WorkspaceApiException.forbidden("READ_ONLY_MODE", "只读模式下禁止执行 Spark 写语句");
            }
            visitor.visit(statement, Set.of());
            return List.copyOf(visitor.accesses);
        }
        catch (WorkspaceApiException e) {
            throw e;
        }
        catch (RuntimeException | StackOverflowError e) {
            throw unsupported();
        }
    }

    private static List<Access> tryAnalyzeSparkIcebergStatement(SparkTableAccess visitor, String normalized, boolean readOnly)
    {
        if (normalized.contains(";")) {
            throw unsupported();
        }
        var callMatch = SPARK_ICEBERG_CALL.matcher(normalized);
        if (callMatch.matches()) {
            String catalog = callMatch.group(1);
            String args = callMatch.group(3);
            if (FORBIDDEN_LOCATION_PROP.matcher(args).find()) {
                throw unsupported();
            }
            var tblMatch = CALL_TABLE_ARG.matcher(args);
            if (!tblMatch.find()) {
                throw unsupported();
            }
            List<String> tblParts = new java.util.ArrayList<>(List.of(tblMatch.group(1).split("\\.")));
            if (tblParts.size() == 2) {
                tblParts.add(0, catalog);
            }
            else if (tblParts.size() == 1) {
                tblParts.add(0, visitor.schema);
                tblParts.add(0, catalog);
            }
            else if (tblParts.size() != 3 || !tblParts.get(0).equalsIgnoreCase(catalog)) {
                throw unsupported();
            }
            visitor.record(QualifiedName.of(tblParts.stream().map(Identifier::new).toList()), true);
            if (readOnly) {
                throw WorkspaceApiException.forbidden("READ_ONLY_MODE", "只读模式下禁止执行 Spark Iceberg 维护过程");
            }
            return List.copyOf(visitor.accesses);
        }
        var ddlMatch = SPARK_ICEBERG_DDL.matcher(normalized);
        if (ddlMatch.matches()) {
            if (FORBIDDEN_LOCATION_PROP.matcher(normalized).find()) {
                throw unsupported();
            }
            visitor.record(parseQualifiedTableToken(ddlMatch.group(1)), true);
            if (readOnly) {
                throw WorkspaceApiException.forbidden("READ_ONLY_MODE", "只读模式下禁止执行 Spark 表变更语句");
            }
            return List.copyOf(visitor.accesses);
        }
        var createMatch = SPARK_CREATE_ICEBERG.matcher(normalized);
        if (createMatch.matches()) {
            if (FORBIDDEN_LOCATION_PROP.matcher(normalized).find()) {
                throw unsupported();
            }
            visitor.record(parseQualifiedTableToken(createMatch.group(1)), true);
            String tail = createMatch.group(2);
            var asQuery = TRAILING_AS_QUERY.matcher(tail);
            if (asQuery.find()) {
                Statement queryStmt = PARSER.createStatement(asQuery.group(1));
                if (!(queryStmt instanceof Query)) {
                    throw unsupported();
                }
                visitor.visit(queryStmt, Set.of());
            }
            else if (tail != null && tail.toUpperCase(Locale.ROOT).matches("(?s).*\\bAS\\s+.*")) {
                throw unsupported();
            }
            if (readOnly) {
                throw WorkspaceApiException.forbidden("READ_ONLY_MODE", "只读模式下禁止执行 Spark 建表语句");
            }
            return List.copyOf(visitor.accesses);
        }
        return null;
    }

    private static QualifiedName parseQualifiedTableToken(String raw)
    {
        String[] parts = raw.replace("\"", "").split("\\.");
        if (parts.length < 1 || parts.length > 3) {
            throw unsupported();
        }
        return QualifiedName.of(java.util.Arrays.stream(parts).map(Identifier::new).toList());
    }

    private void record(QualifiedName name, boolean write)
    {
        List<String> parts = name.getParts();
        if (parts.size() > 3 || parts.stream().anyMatch(part -> !NAME.matcher(part).matches())) {
            throw unsupported();
        }
        // A registered catalog cannot safely be interpreted as the database in a two-part name.
        if (parts.size() == 2 && catalogPermissions.containsKey(parts.getFirst())) {
            throw unsupported();
        }
        String catalog = parts.size() == 3 ? parts.getFirst() : DEFAULT_CATALOG;
        String permission = catalogPermissions.get(catalog);
        if (permission == null || permission.isBlank()) {
            throw WorkspaceApiException.forbidden("CATALOG_DENIED", "Spark 目录未登记企业授权标识");
        }
        String database = parts.size() >= 2 ? parts.get(parts.size() - 2) : schema;
        accesses.add(new Access(permission, database, parts.getLast(), write));
    }

    private void visit(Node node, Set<String> ctes)
    {
        if (node instanceof Query query) {
            if (!query.getSessionProperties().isEmpty() || !query.getFunctions().isEmpty()) {
                throw unsupported();
            }
            if (query.getWith().isPresent()) {
                With with = query.getWith().get();
                if (with.isRecursive()) {
                    throw unsupported();
                }
                Set<String> scope = new HashSet<>(ctes);
                for (WithQuery item : with.getQueries()) {
                    // An alias does not shadow a physical table inside its own definition.
                    visit(item.getQuery(), scope);
                    scope.add(item.getName().getValue().toLowerCase(Locale.ROOT));
                }
                for (Node child : query.getChildren()) {
                    if (child != with) {
                        visit(child, scope);
                    }
                }
                return;
            }
        }
        if (node instanceof Table table) {
            QualifiedName name = table.getName();
            if (table.getBranch().isPresent() || table.getQueryPeriod().isPresent()) {
                throw unsupported();
            }
            if (name.getParts().size() != 1
                    || !ctes.contains(name.getOriginalParts().getFirst().getValue().toLowerCase(Locale.ROOT))) {
                record(name, false);
            }
        }
        if (node instanceof TableFunctionInvocation || node instanceof Property || node instanceof LikeClause) {
            throw unsupported();
        }
        if (node instanceof FunctionCall function && FORBIDDEN_FUNCTIONS.contains(function.getName().getSuffix())) {
            throw WorkspaceApiException.forbidden("FORBIDDEN_FUNCTION", "Spark ETL 禁止调用反射或动态标识符函数");
        }
        for (Node child : node.getChildren()) {
            visit(child, ctes);
        }
    }

    // Translate only lexical forms with an unambiguous table name. Spark still executes the original SQL.
    private static String parserInput(String sql)
    {
        if (sql.length() > 524_288 || sql.contains("${") || sql.contains("\\")) {
            throw unsupported();
        }
        StringBuilder out = new StringBuilder(sql.length());
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (sql.startsWith("--", i)) {
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                out.append(' ');
            }
            else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0 || sql.startsWith("/*+", i) || sql.substring(i + 2, end).contains("/*")) {
                    throw unsupported();
                }
                i = end + 1;
                out.append(' ');
            }
            else if (c == '\'') {
                int j = i + 1;
                boolean closed = false;
                while (j < sql.length()) {
                    if (sql.charAt(j) == '\'') {
                        if (j + 1 < sql.length() && sql.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        closed = true;
                        break;
                    }
                    j++;
                }
                if (!closed) {
                    throw unsupported();
                }
                out.append(sql, i, j + 1);
                i = j;
            }
            else if (c == '`') {
                int end = sql.indexOf('`', i + 1);
                if (end < 0) {
                    throw unsupported();
                }
                String identifier = sql.substring(i + 1, end);
                if (!NAME.matcher(identifier).matches() || sql.startsWith("``", end)) {
                    throw unsupported();
                }
                out.append('"').append(identifier).append('"');
                i = end;
            }
            else if (c == '"') {
                throw unsupported();
            }
            else {
                out.append(c);
            }
        }
        String input = out.toString().strip();
        if (input.endsWith(";")) {
            input = input.substring(0, input.length() - 1);
        }
        input = INSERT.matcher(input).replaceFirst("INSERT INTO ");
        return CTAS.matcher(input).replaceFirst("$1 AS ");
    }

    private static WorkspaceApiException unsupported()
    {
        return WorkspaceApiException.badRequest("UNSUPPORTED_STATEMENT", "无法完整识别 Spark SQL 的读写表，请使用受支持的单条 SQL 和明确的表名");
    }
}
