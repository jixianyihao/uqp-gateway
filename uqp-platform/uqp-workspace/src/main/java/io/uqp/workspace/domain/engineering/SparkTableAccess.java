package io.uqp.workspace.domain.engineering;

import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.CreateTable;
import io.trino.sql.tree.CreateTableAsSelect;
import io.trino.sql.tree.Delete;
import io.trino.sql.tree.DropTable;
import io.trino.sql.tree.FunctionCall;
import io.trino.sql.tree.Insert;
import io.trino.sql.tree.LikeClause;
import io.trino.sql.tree.Merge;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.Property;
import io.trino.sql.tree.QualifiedName;
import io.trino.sql.tree.Query;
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
            Statement statement = PARSER.createStatement(parserInput(sql));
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
                    scope.add(item.getName().getValue());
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
            if (name.getParts().size() != 1 || !ctes.contains(name.getOriginalParts().getFirst().getValue())) {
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
            else if (c == '\'' || c == '`') {
                int end = sql.indexOf(c, i + 1);
                if (end < 0) {
                    throw unsupported();
                }
                if (c == '`') {
                    String identifier = sql.substring(i + 1, end);
                    if (!NAME.matcher(identifier).matches() || sql.startsWith("``", end)) {
                        throw unsupported();
                    }
                    out.append('"').append(identifier).append('"');
                }
                else {
                    out.append(sql, i, end + 1);
                }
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
