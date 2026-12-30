package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.AddColumn;
import io.trino.sql.tree.Call;
import io.trino.sql.tree.CallArgument;
import io.trino.sql.tree.Comment;
import io.trino.sql.tree.CreateBranch;
import io.trino.sql.tree.CreateCatalog;
import io.trino.sql.tree.CreateMaterializedView;
import io.trino.sql.tree.CreateSchema;
import io.trino.sql.tree.CreateTable;
import io.trino.sql.tree.CreateTableAsSelect;
import io.trino.sql.tree.CreateView;
import io.trino.sql.tree.Delete;
import io.trino.sql.tree.DropBranch;
import io.trino.sql.tree.DropCatalog;
import io.trino.sql.tree.DropColumn;
import io.trino.sql.tree.DropDefaultValue;
import io.trino.sql.tree.DropMaterializedView;
import io.trino.sql.tree.DropNotNullConstraint;
import io.trino.sql.tree.DropSchema;
import io.trino.sql.tree.DropTable;
import io.trino.sql.tree.DropView;
import io.trino.sql.tree.Explain;
import io.trino.sql.tree.ExplainAnalyze;
import io.trino.sql.tree.FastForwardBranch;
import io.trino.sql.tree.Insert;
import io.trino.sql.tree.Merge;
import io.trino.sql.tree.QualifiedName;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.RefreshMaterializedView;
import io.trino.sql.tree.RefreshView;
import io.trino.sql.tree.RenameColumn;
import io.trino.sql.tree.RenameMaterializedView;
import io.trino.sql.tree.RenameSchema;
import io.trino.sql.tree.RenameTable;
import io.trino.sql.tree.RenameView;
import io.trino.sql.tree.SetAuthorizationStatement;
import io.trino.sql.tree.SetColumnType;
import io.trino.sql.tree.SetDefaultValue;
import io.trino.sql.tree.SetProperties;
import io.trino.sql.tree.ShowCatalogs;
import io.trino.sql.tree.ShowColumns;
import io.trino.sql.tree.ShowCreate;
import io.trino.sql.tree.ShowFunctions;
import io.trino.sql.tree.ShowSchemas;
import io.trino.sql.tree.ShowSession;
import io.trino.sql.tree.ShowStats;
import io.trino.sql.tree.ShowTables;
import io.trino.sql.tree.Statement;
import io.trino.sql.tree.StringLiteral;
import io.trino.sql.tree.TableExecute;
import io.trino.sql.tree.TruncateTable;
import io.trino.sql.tree.Update;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.GovernanceConfig;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import io.uqp.workspace.domain.engineering.SparkEtlClient;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.gateway.TrinoStatementBridge.ResultReader;
import io.uqp.workspace.store.WorkspaceStore;

import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.SqlSafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/**
 * Unified Data Approval Service for the 4 production Workspace workflows:
 * <ol>
 *   <li>{@code TABLE_DDL}: controlled table / Iceberg schema, partition, property, maintenance & rollback changes.</li>
 *   <li>{@code DATA_INGESTION}: controlled small-file ingestion to real lakehouse tables & batch pipeline release.</li>
 *   <li>{@code DATA_EXPORT}: threshold-gated statement downloads with single-use approval tickets.</li>
 *   <li>{@code ETL_RELEASE}: immutable job release snapshots bound to an OAuth2.0 {@code SERVICE_PRINCIPAL}.</li>
 * </ol>
 */
public final class ApprovalService
{
    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private static final Set<String> ALLOWED_INGEST_TYPES = Set.of("BIGINT", "DOUBLE", "VARCHAR", "BOOLEAN", "DATE", "TIMESTAMP");
    private static final Set<String> ALLOWED_WRITE_MODES = Set.of("CREATE", "APPEND", "OVERWRITE");
    private static final int MAX_FILE_INGEST_ROWS = 5_000;
    private static final int FILE_INGEST_BATCH_SIZE = 200;
    private static final int MAX_INGEST_SQL_CHARS = 512 * 1024;
    private static final String VALIDATE_INSERT = "EXPLAIN (TYPE VALIDATE) ";
    private static final SqlParser SQL_PARSER = new SqlParser();

    private static final Pattern DDL_TARGET = Pattern.compile(
            "(?is)^(?:CREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:TABLE|MATERIALIZED\\s+VIEW|VIEW|SCHEMA)\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?|"
                    + "CREATE\\s+(?:OR\\s+REPLACE\\s+)?BRANCH\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[a-zA-Z0-9_]+\\s+IN\\s+TABLE\\s+|"
                    + "DROP\\s+BRANCH\\s+(?:IF\\s+EXISTS\\s+)?[a-zA-Z0-9_]+\\s+IN\\s+TABLE\\s+|"
                    + "ALTER\\s+(?:TABLE|MATERIALIZED\\s+VIEW|VIEW|SCHEMA)\\s+(?:IF\\s+EXISTS\\s+)?|"
                    + "DROP\\s+(?:TABLE|MATERIALIZED\\s+VIEW|VIEW|SCHEMA)\\s+(?:IF\\s+EXISTS\\s+)?|"
                    + "TRUNCATE\\s+TABLE\\s+|"
                    + "COMMENT\\s+ON\\s+(?:TABLE|COLUMN)\\s+)([`\"a-zA-Z0-9_.-]+)");
    private static final Pattern CALL_PREFIX = Pattern.compile(
            "(?is)^CALL\\s+([a-zA-Z0-9_]+)\\.system\\.([a-zA-Z0-9_]+)\\s*\\((.*)\\)$");
    private static final Pattern CALL_SCHEMA_TABLE = Pattern.compile(
            "(?i)(?:schema(?:_name)?\\s*=>\\s*)?'([a-zA-Z0-9_]+)'\\s*,\\s*(?:table(?:_name)?\\s*=>\\s*)?'([a-zA-Z0-9_]+)'");
    private static final Pattern CALL_SINGLE_TABLE = Pattern.compile(
            "(?i)\\btable\\s*=>\\s*'([a-zA-Z0-9_.]+)'");
    private static final Pattern INSERT_OVERWRITE_PREFIX = Pattern.compile(
            "(?is)^INSERT\\s+(?:INTO|OVERWRITE)\\s+(?:TABLE\\s+)?");

    public record DdlClassification(
            boolean isDdl,
            String ddlType,
            String riskLevel,
            String targetTable,
            String targetSchema,
            boolean sandbox) {}

    private final PrincipalStore principalStore;
    private final ApprovalStore approvalStore;
    private final WorkspaceStore workspaceStore;
    private final EngineeringStore engineeringStore;
    private final JobTaskPreflight preflight;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final SparkEtlClient sparkEtl;
    private final HttpClient http;
    private final GovernanceConfig config;
    private final String defaultOidcIssuer;
    private volatile GitReleaseService gitReleases;

    public void enableGitReleases(GitReleaseService service)
    {
        gitReleases = java.util.Objects.requireNonNull(service);
    }

    public GitReleaseService gitReleases()
    {
        return gitReleases;
    }

    Map<String, Object> repositories(AuthenticatedUser user, String jobId)
    {
        return gitReleases == null ? Map.of("enabled", false, "connected", false, "repositories", List.of())
                : gitReleases.repositories(user, jobId);
    }

    Map<String, Object> syncGit(AuthenticatedUser user, String id)
    {
        if (gitReleases == null) {
            throw new WorkspaceApiException(503, "GIT_REVIEW_NOT_CONFIGURED", "尚未启用 Git 发布");
        }
        return gitReleases.sync(user, id);
    }

    public ApprovalService(
            PrincipalStore principalStore,
            ApprovalStore approvalStore,
            WorkspaceStore workspaceStore,
            EngineeringStore engineeringStore,
            JobTaskPreflight preflight,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            SparkEtlClient sparkEtl,
            HttpClient http,
            GovernanceConfig config,
            String defaultOidcIssuer)
    {
        this.principalStore = principalStore;
        this.approvalStore = approvalStore;
        this.workspaceStore = workspaceStore;
        this.engineeringStore = engineeringStore;
        this.preflight = preflight;
        this.auth = auth;
        this.bridge = bridge;
        this.sparkEtl = sparkEtl;
        this.http = http;
        this.config = config == null ? GovernanceConfig.DEFAULT : config;
        this.defaultOidcIssuer = nonBlank(defaultOidcIssuer, "corp-oidc");
    }

    public GovernanceConfig config()
    {
        return config;
    }

    public Map<String, Object> publicConfig()
    {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requireDdlApproval", config.requireDdlApproval());
        out.put("requireEtlApproval", config.requireEtlApproval());
        out.put("exportFreeRowLimit", config.exportFreeRowLimit());
        out.put("enforceSoD", config.enforceSoD());
        out.put("approvalTtlHours", config.approvalTtlHours());
        out.put("sandboxSchemaPrefixes", List.copyOf(config.sandboxSchemaPrefixes()));
        out.put("oaWebhookConfigured", !config.oaWebhookUrl().isBlank());
        return out;
    }

    public DdlClassification classifyDdl(String rawSql, String defaultSchema)
    {
        String sql = stripCommentsAndTrailingSemicolon(rawSql);
        if (sql.isEmpty()) {
            return new DdlClassification(false, "UNKNOWN", "LOW", "", nonBlank(defaultSchema, ""), false);
        }
        String normalized = sql.replaceAll("\\s+", " ").trim();
        String upper = normalized.toUpperCase(Locale.ROOT);
        String fallbackSchema = defaultSchema == null ? "" : defaultSchema.trim();

        // AST-first classification via Trino SqlParser prevents whitespace/formatting DDL bypasses.
        DdlClassification astResult = tryClassifyDdlAst(sql, upper, fallbackSchema);
        if (astResult != null) {
            return astResult;
        }

        boolean isDdl = false;
        String ddlType = "QUERY";
        String risk = "MEDIUM";
        String target = "";
        String schema = fallbackSchema;
        boolean schemaTarget = false;

        if (upper.startsWith("DROP TABLE ") || upper.startsWith("DROP VIEW ")
                || upper.startsWith("DROP MATERIALIZED VIEW ") || upper.startsWith("TRUNCATE TABLE ")) {
            isDdl = true;
            ddlType = upper.startsWith("TRUNCATE ") ? "TRUNCATE_TABLE" : "DROP_OBJECT";
            risk = "CRITICAL";
        }
        else if (upper.startsWith("DROP SCHEMA ")) {
            isDdl = true;
            ddlType = "DROP_SCHEMA";
            risk = "CRITICAL";
            schemaTarget = true;
        }
        else if (upper.startsWith("CREATE SCHEMA ")) {
            isDdl = true;
            ddlType = "CREATE_SCHEMA";
            risk = "HIGH";
            schemaTarget = true;
        }
        else if (upper.startsWith("ALTER SCHEMA ")) {
            isDdl = true;
            ddlType = "ALTER_SCHEMA";
            risk = "HIGH";
            schemaTarget = true;
        }
        else if (upper.startsWith("ALTER VIEW ") || upper.startsWith("ALTER MATERIALIZED VIEW ")) {
            isDdl = true;
            ddlType = "ALTER_VIEW";
            risk = "HIGH";
        }
        else if (upper.startsWith("ALTER TABLE ")) {
            isDdl = true;
            if (upper.contains(" EXECUTE ")) {
                ddlType = "ICEBERG_MAINTENANCE";
                risk = (upper.contains("EXPIRE_SNAPSHOTS") || upper.contains("REMOVE_ORPHAN_FILES")) ? "CRITICAL" : "MEDIUM";
            }
            else if (upper.contains("SET PROPERTIES") || upper.contains("PARTITION FIELD")
                    || upper.contains("TBLPROPERTIES") || upper.contains("ORDERED BY")) {
                ddlType = "ICEBERG_EVOLUTION";
                risk = "HIGH";
            }
            else if (upper.contains("CREATE BRANCH") || upper.contains("DROP BRANCH") || upper.contains("FAST FORWARD")) {
                ddlType = "ICEBERG_BRANCH";
                risk = "HIGH";
            }
            else if (upper.contains("ADD COLUMN")) {
                ddlType = "ALTER_ADD_COLUMN";
                risk = "MEDIUM";
            }
            else {
                ddlType = "ALTER_TABLE";
                risk = "HIGH";
            }
        }
        else if (upper.startsWith("CREATE BRANCH ") || upper.startsWith("CREATE OR REPLACE BRANCH ")
                || upper.startsWith("DROP BRANCH ")) {
            isDdl = true;
            ddlType = "ICEBERG_BRANCH";
            risk = "HIGH";
        }
        else if (upper.startsWith("CREATE TABLE ") || upper.startsWith("CREATE OR REPLACE TABLE ")
                || upper.startsWith("CREATE VIEW ") || upper.startsWith("CREATE OR REPLACE VIEW ")
                || upper.startsWith("CREATE MATERIALIZED VIEW ") || upper.startsWith("CREATE OR REPLACE MATERIALIZED VIEW ")) {
            isDdl = true;
            ddlType = upper.contains(" AS ") ? "CTAS" : "CREATE_OBJECT";
            risk = "MEDIUM";
        }
        else if (upper.startsWith("COMMENT ON ")) {
            isDdl = true;
            ddlType = "COMMENT";
            risk = "LOW";
        }
        else if (upper.startsWith("CALL ")) {
            Matcher cm = CALL_PREFIX.matcher(normalized);
            if (cm.matches()) {
                isDdl = true;
                String proc = cm.group(2).toLowerCase(Locale.ROOT);
                ddlType = "ICEBERG_CALL_" + proc.toUpperCase(Locale.ROOT);
                risk = "rewrite_data_files".equals(proc) ? "MEDIUM" : "CRITICAL";
                String args = cm.group(3);
                Matcher st = CALL_SCHEMA_TABLE.matcher(args);
                if (st.find()) {
                    schema = st.group(1);
                    target = cm.group(1) + "." + st.group(1) + "." + st.group(2);
                }
                else {
                    Matcher one = CALL_SINGLE_TABLE.matcher(args);
                    if (one.find()) {
                        target = one.group(1);
                        String[] parts = target.split("\\.");
                        if (parts.length >= 2) {
                            schema = parts[parts.length - 2];
                        }
                    }
                }
            }
        }

        if (isDdl && target.isEmpty()) {
            Matcher dm = DDL_TARGET.matcher(normalized);
            if (dm.find()) {
                target = dm.group(1).replace("`", "").replace("\"", "");
                String[] parts = target.split("\\.");
                if (schemaTarget && parts.length >= 1) {
                    schema = parts[parts.length - 1];
                }
                else if (upper.startsWith("COMMENT ON COLUMN ") && parts.length >= 3) {
                    schema = parts[parts.length - 3];
                }
                else if (!upper.startsWith("COMMENT ON COLUMN ") && parts.length >= 2) {
                    schema = parts[parts.length - 2];
                }
            }
        }

        boolean sandbox = isDdl && config.isSandboxSchema(schema);
        return new DdlClassification(isDdl, ddlType, risk, target, schema, sandbox);
    }

    private DdlClassification tryClassifyDdlAst(String sql, String upper, String fallbackSchema)
    {
        Statement stmt;
        try {
            stmt = SQL_PARSER.createStatement(sql);
        }
        catch (RuntimeException ignored) {
            // Spark/Iceberg extensions (e.g. USING ICEBERG, ADD PARTITION FIELD) fall through to normalized rules.
            return null;
        }
        return switch (stmt) {
            case DropTable s -> tableDdl("DROP_OBJECT", "CRITICAL", s.getTableName(), fallbackSchema);
            case DropView s -> tableDdl("DROP_OBJECT", "CRITICAL", s.getName(), fallbackSchema);
            case DropMaterializedView s -> tableDdl("DROP_OBJECT", "CRITICAL", s.getName(), fallbackSchema);
            case TruncateTable s -> tableDdl("TRUNCATE_TABLE", "CRITICAL", s.getTableName(), fallbackSchema);
            case DropSchema s -> schemaDdl("DROP_SCHEMA", "CRITICAL", s.getSchemaName());
            case CreateSchema s -> schemaDdl("CREATE_SCHEMA", "HIGH", s.getSchemaName());
            case RenameSchema s -> schemaDdl("ALTER_SCHEMA", "HIGH", s.getSource());
            case DropCatalog s -> catalogDdl("DROP_CATALOG", "CRITICAL", s.getCatalogName().getValue());
            case CreateCatalog s -> catalogDdl("CREATE_CATALOG", "HIGH", s.getCatalogName().getValue());
            case CreateTable s -> tableDdl("CREATE_OBJECT", "MEDIUM", s.getName(), fallbackSchema);
            case CreateTableAsSelect s -> tableDdl("CTAS", "MEDIUM", s.getName(), fallbackSchema);
            case CreateView s -> tableDdl("CREATE_OBJECT", "MEDIUM", s.getName(), fallbackSchema);
            case CreateMaterializedView s -> tableDdl("CREATE_OBJECT", "MEDIUM", s.getName(), fallbackSchema);
            case RenameView s -> tableDdl("ALTER_VIEW", "HIGH", s.getSource(), fallbackSchema);
            case RenameMaterializedView s -> tableDdl("ALTER_VIEW", "HIGH", s.getSource(), fallbackSchema);
            case RefreshView s -> tableDdl("ALTER_VIEW", "MEDIUM", s.getName(), fallbackSchema);
            case RefreshMaterializedView s -> tableDdl("MATERIALIZED_VIEW", "MEDIUM", s.getName(), fallbackSchema);
            case TableExecute s -> tableDdl(
                    "ICEBERG_MAINTENANCE",
                    (upper.contains("EXPIRE_SNAPSHOTS") || upper.contains("REMOVE_ORPHAN_FILES")) ? "CRITICAL" : "MEDIUM",
                    s.getTable().getName(),
                    fallbackSchema);
            case SetProperties s -> tableDdl("ICEBERG_EVOLUTION", "HIGH", s.getName(), fallbackSchema);
            case CreateBranch s -> tableDdl("ICEBERG_BRANCH", "HIGH", s.getTableName(), fallbackSchema);
            case DropBranch s -> tableDdl("ICEBERG_BRANCH", "HIGH", s.getTableName(), fallbackSchema);
            case FastForwardBranch s -> tableDdl("ICEBERG_BRANCH", "HIGH", s.getTableName(), fallbackSchema);
            case AddColumn s -> tableDdl("ALTER_ADD_COLUMN", "MEDIUM", s.getName(), fallbackSchema);
            case DropColumn s -> tableDdl("ALTER_TABLE", "HIGH", s.getTable(), fallbackSchema);
            case RenameColumn s -> tableDdl("ALTER_TABLE", "HIGH", s.getTable(), fallbackSchema);
            case SetColumnType s -> tableDdl("ALTER_TABLE", "HIGH", s.getTableName(), fallbackSchema);
            case SetDefaultValue s -> tableDdl("ALTER_TABLE", "HIGH", s.getTableName(), fallbackSchema);
            case DropDefaultValue s -> tableDdl("ALTER_TABLE", "HIGH", s.getTableName(), fallbackSchema);
            case DropNotNullConstraint s -> tableDdl("ALTER_TABLE", "HIGH", s.getTable(), fallbackSchema);
            case RenameTable s -> tableDdl("ALTER_TABLE", "HIGH", s.getSource(), fallbackSchema);
            case SetAuthorizationStatement s -> tableDdl("ALTER_AUTHORIZATION", "HIGH", s.getSource(), fallbackSchema);
            case Comment s -> {
                String target = s.getName().toString();
                List<String> parts = s.getName().getParts();
                String schema = fallbackSchema;
                if (s.getType() == Comment.Type.COLUMN && parts.size() >= 3) {
                    schema = parts.get(parts.size() - 3);
                }
                else if (s.getType() != Comment.Type.COLUMN && parts.size() >= 2) {
                    schema = parts.get(parts.size() - 2);
                }
                yield new DdlClassification(true, "COMMENT", "LOW", target, schema, config.isSandboxSchema(schema));
            }
            case Call s -> classifyCallAst(s, fallbackSchema);
            default -> new DdlClassification(false, "QUERY", "LOW", "", fallbackSchema, false);
        };
    }

    private DdlClassification classifyCallAst(Call call, String fallbackSchema)
    {
        List<String> parts = call.getName().getParts();
        boolean isSystemProc = (parts.size() == 2 && "system".equalsIgnoreCase(parts.get(0)))
                || (parts.size() == 3 && "system".equalsIgnoreCase(parts.get(1)));
        if (!isSystemProc) {
            return null;
        }
        String catalogPrefix = parts.size() == 3 ? parts.get(0) : "";
        String proc = parts.getLast().toLowerCase(Locale.ROOT);
        String risk = ("rewrite_data_files".equals(proc) || "optimize".equals(proc)) ? "MEDIUM" : "CRITICAL";
        String argSchema = "";
        String argTable = "";
        for (CallArgument arg : call.getArguments()) {
            if (!(arg.getValue() instanceof StringLiteral lit)) {
                continue;
            }
            String val = lit.getValue().trim();
            String name = arg.getName().map(id -> id.getValue().toLowerCase(Locale.ROOT)).orElse("");
            if ("schema".equals(name) || "schema_name".equals(name)) {
                argSchema = val;
            }
            else if ("table".equals(name) || "table_name".equals(name)) {
                argTable = val;
            }
        }
        String schema = fallbackSchema;
        String target = "";
        if (!argSchema.isEmpty() && !argTable.isEmpty()) {
            schema = argSchema;
            target = catalogPrefix.isEmpty() ? argSchema + "." + argTable : catalogPrefix + "." + argSchema + "." + argTable;
        }
        else if (!argTable.isEmpty()) {
            target = argTable;
            String[] tparts = argTable.split("\\.");
            if (tparts.length >= 2) {
                schema = tparts[tparts.length - 2];
            }
        }
        else if (!argSchema.isEmpty()) {
            schema = argSchema;
            target = catalogPrefix.isEmpty() ? argSchema : catalogPrefix + "." + argSchema;
        }
        boolean sandbox = !schema.isEmpty() && config.isSandboxSchema(schema);
        return new DdlClassification(true, "ICEBERG_CALL_" + proc.toUpperCase(Locale.ROOT), risk, target, schema, sandbox);
    }

    /**
     * Checks whether all DDL or DML write targets of an ETL SQL statement stay strictly inside sandbox schemas.
     * Fails closed ({@code false}) if a write statement cannot be statically classified.
     */
    public boolean allWriteTargetsInSandbox(String rawSql, String defaultSchema)
    {
        DdlClassification ddl = classifyDdl(rawSql, defaultSchema);
        if (ddl.isDdl()) {
            return ddl.sandbox();
        }
        String sql = stripCommentsAndTrailingSemicolon(rawSql);
        if (sql.isEmpty()) {
            return false;
        }
        String fallbackSchema = defaultSchema == null ? "" : defaultSchema.trim();
        String normalized = INSERT_OVERWRITE_PREFIX.matcher(sql).replaceFirst("INSERT INTO ");
        try {
            Statement stmt = SQL_PARSER.createStatement(normalized);
            return switch (stmt) {
                case Insert ins -> isTargetInSandbox(ins.getTarget(), fallbackSchema);
                case Delete del -> isTargetInSandbox(del.getTable().getName(), fallbackSchema);
                case Update upd -> isTargetInSandbox(upd.getTable().getName(), fallbackSchema);
                case Merge mrg -> isTargetInSandbox(mrg.getTargetTable().getName(), fallbackSchema);
                case Query _, ShowTables _, ShowSchemas _, ShowCatalogs _, ShowColumns _,
                     ShowCreate _, ShowStats _, ShowFunctions _, ShowSession _ -> true;
                case Explain e -> allWriteTargetsInSandbox(e.getStatement(), fallbackSchema);
                case ExplainAnalyze ea -> allWriteTargetsInSandbox(ea.getStatement(), fallbackSchema);
                default -> false;
            };
        }
        catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean allWriteTargetsInSandbox(Statement stmt, String fallbackSchema)
    {
        return switch (stmt) {
            case Insert ins -> isTargetInSandbox(ins.getTarget(), fallbackSchema);
            case Delete del -> isTargetInSandbox(del.getTable().getName(), fallbackSchema);
            case Update upd -> isTargetInSandbox(upd.getTable().getName(), fallbackSchema);
            case Merge mrg -> isTargetInSandbox(mrg.getTargetTable().getName(), fallbackSchema);
            case Query _, ShowTables _, ShowSchemas _, ShowCatalogs _, ShowColumns _,
                 ShowCreate _, ShowStats _, ShowFunctions _, ShowSession _ -> true;
            default -> false;
        };
    }

    private boolean isTargetInSandbox(QualifiedName name, String fallbackSchema)
    {
        List<String> parts = name.getParts();
        String schema = parts.size() >= 2 ? parts.get(parts.size() - 2) : fallbackSchema;
        return !schema.isEmpty() && config.isSandboxSchema(schema);
    }

    private DdlClassification tableDdl(String ddlType, String risk, QualifiedName name, String fallbackSchema)
    {
        String target = name.toString();
        List<String> parts = name.getParts();
        String schema = parts.size() >= 2 ? parts.get(parts.size() - 2) : fallbackSchema;
        return new DdlClassification(true, ddlType, risk, target, schema, config.isSandboxSchema(schema));
    }

    private DdlClassification schemaDdl(String ddlType, String risk, QualifiedName name)
    {
        String target = name.toString();
        List<String> parts = name.getParts();
        String schema = parts.isEmpty() ? "" : parts.get(parts.size() - 1);
        return new DdlClassification(true, ddlType, risk, target, schema, config.isSandboxSchema(schema));
    }

    private DdlClassification catalogDdl(String ddlType, String risk, String catalog)
    {
        return new DdlClassification(true, ddlType, risk, catalog, "", false);
    }

    /**
     * Enforces the production DDL approval gate on interactive SQL / Spark execution endpoints.
     */
    public void enforceDdlGate(String sql, String schema)
    {
        if (!config.requireDdlApproval()) {
            return;
        }
        DdlClassification c = classifyDdl(sql, schema);
        if (c.isDdl() && !c.sandbox()) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("ddlType", c.ddlType());
            meta.put("riskLevel", c.riskLevel());
            meta.put("targetTable", c.targetTable());
            meta.put("targetSchema", c.targetSchema());
            throw new WorkspaceApiException(
                    403,
                    "DDL_APPROVAL_REQUIRED",
                    "生产库表变更（" + c.ddlType() + "）须经统一审批中心批准后执行；沙箱库（"
                            + String.join("/", config.sandboxSchemaPrefixes()) + "）可直接调试",
                    meta);
        }
    }

    EtlRelease verifiedJobRelease(Map<String, Object> job)
    {
        String tenant = str(job.get("tenantId"));
        String approvalId = str(job.get("approvedApprovalId"));
        String digest = str(job.get("approvedPayloadSha256"));
        JsonNode payload = approvalStore.executedRelease(tenant, approvalId, digest);
        if (payload.has("repositoryId")) {
            if (gitReleases == null) throw EtlRelease.approvalRequired();
            return gitReleases.release(job, approvalId, digest, payload);
        }
        if (gitReleases != null) throw EtlRelease.approvalRequired();
        Map<String, Object> sp = principalStore.requireActiveServicePrincipal(tenant, str(job.get("servicePrincipalId")));
        return EtlRelease.verify(approvalId, digest, payload, job, sp, preflight.releaseDagId());
    }

    public static void requireApprovedPipeline(Map<String, Object> pipeline, String pipelineId)
    {
        String approvedSha = str(pipeline.get("approvedPayloadSha256"));
        String expectedSha = computePipelineSha256(pipeline, str(pipeline.get("servicePrincipalId")));
        if (approvedSha.isEmpty() || !approvedSha.equals(expectedSha)) {
            throw new WorkspaceApiException(
                    403,
                    "INGESTION_APPROVAL_REQUIRED",
                    "数据入湖管道尚未通过上线审批，请先绑定 OAuth2.0 服务主体并提交审批",
                    Map.of("pipelineId", pipelineId));
        }
    }

    public static String computePipelineSha256(Map<String, Object> pipeline, String servicePrincipalId)
    {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("mode", "PIPELINE");
        canonical.put("pipelineId", str(pipeline.get("id")));
        canonical.put("connectorType", str(pipeline.get("connectorType")));
        canonical.put("targetCid", str(pipeline.get("targetCid")));
        canonical.put("targetEngine", str(pipeline.get("targetEngine")));
        canonical.put("targetCatalog", str(pipeline.get("targetCatalog")));
        canonical.put("targetSchema", str(pipeline.get("targetSchema")));
        canonical.put("targetTable", str(pipeline.get("targetTable")));
        canonical.put("scheduleCron", str(pipeline.get("scheduleCron")));
        canonical.put("servicePrincipalId", nonBlank(servicePrincipalId, ""));
        return ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(canonical));
    }

    public static String computeExportSha256(String statementId, String format)
    {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("statementId", statementId);
        canonical.put("format", format.toLowerCase(Locale.ROOT));
        return ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(canonical));
    }

    public Map<String, Object> submit(AuthenticatedUser user, String clientIp, JsonNode body)
    {
        String kind = body.path("kind").asText("").trim().toUpperCase(Locale.ROOT);
        if (!ApprovalStore.VALID_KINDS.contains(kind)) {
            throw WorkspaceApiException.badRequest("INVALID_APPROVAL_KIND",
                    "审批类型仅支持 TABLE_DDL / DATA_INGESTION / DATA_EXPORT / ETL_RELEASE");
        }
        String reason = body.path("reason").asText("").trim();
        Map<String, Object> requester = principalStore.ensureUserPrincipal(user, defaultOidcIssuer);
        String reqPid = str(requester.get("id"));
        String reqSub = str(requester.get("oauthSub"));
        JsonNode payloadNode = body.path("payload");

        String title = body.path("title").asText("").trim();
        String riskLevel;
        String targetSummary;
        Map<String, Object> canonicalPayload = new LinkedHashMap<>();
        Map<String, Object> checkedJob = null;
        String sha256;

        switch (kind) {
            case ApprovalStore.KIND_TABLE_DDL -> {
                String sql = payloadNode.path("sql").asText("").trim();
                if (sql.isEmpty()) {
                    throw WorkspaceApiException.badRequest("EMPTY_SQL", "表变更 SQL 不能为空");
                }
                String engine = nonBlank(payloadNode.path("engine").asText(""), "TRINO").toUpperCase(Locale.ROOT);
                String cid = payloadNode.path("cid").asText("").trim();
                String catalog = payloadNode.path("catalog").asText("").trim();
                String schema = payloadNode.path("schema").asText("").trim();
                DdlClassification c = classifyDdl(sql, schema);
                if (!c.isDdl()) {
                    throw WorkspaceApiException.badRequest("NOT_A_DDL", "请提交受支持的表变更或 Iceberg 维护语句");
                }
                preflightTableWrite(user, clientIp, engine, cid, catalog, schema, sql, "ddl-req");
                canonicalPayload.put("engine", engine);
                canonicalPayload.put("cid", cid);
                canonicalPayload.put("catalog", catalog);
                canonicalPayload.put("schema", schema);
                canonicalPayload.put("sql", sql);
                canonicalPayload.put("ddlType", c.ddlType());
                canonicalPayload.put("targetTable", c.targetTable());
                riskLevel = c.riskLevel();
                targetSummary = engine + " · " + c.ddlType() + " · " + nonBlank(c.targetTable(), catalog + "." + schema);
                if (title.isEmpty()) {
                    title = "表变更[" + c.ddlType() + "]: " + nonBlank(c.targetTable(), "未命名表");
                }
                sha256 = ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(canonicalPayload));
            }
            case ApprovalStore.KIND_DATA_INGESTION -> {
                String mode = nonBlank(payloadNode.path("mode").asText(""), "FILE_UPLOAD").toUpperCase(Locale.ROOT);
                if ("FILE_UPLOAD".equals(mode)) {
                    String fileName = nonBlank(payloadNode.path("fileName").asText(""), "upload.csv");
                    String engine = ingestionOption(payloadNode, "targetEngine", "TRINO", Set.of("TRINO", "SPARK"));
                    String cid = payloadNode.path("targetCid").asText("").trim();
                    String catalog = payloadNode.path("targetCatalog").asText("").trim();
                    String schema = SqlSafetyGuard.requireSafeIdent(payloadNode.path("targetSchema").asText(""), "目标 Schema");
                    String table = SqlSafetyGuard.requireSafeIdent(payloadNode.path("targetTable").asText(""), "目标表名");
                    String writeMode = ingestionOption(payloadNode, "writeMode", "CREATE", ALLOWED_WRITE_MODES);
                    List<Map<String, String>> columns = validateIngestionColumns(payloadNode.get("columns"));
                    List<List<String>> rows = validateIngestionRows(payloadNode.get("rows"), columns);
                    String fqn = SqlSafetyGuard.buildQualifiedTable(engine, catalog, schema, table);
                    if ("OVERWRITE".equals(writeMode)) {
                        // Reject oversized uploads before asking an approver to review them.
                        ingestionInserts(engine, catalog, fqn, writeMode, columns, rows);
                    }
                    // Preflight WRITE authorization on the target table before creating approval
                    String probeDdl = buildCreateTableSql(fqn, columns);
                    preflightTableWrite(user, clientIp, engine, cid, catalog, schema, probeDdl, "ingest-req");

                    canonicalPayload.put("mode", "FILE_UPLOAD");
                    canonicalPayload.put("fileName", fileName);
                    canonicalPayload.put("targetEngine", engine);
                    canonicalPayload.put("targetCid", cid);
                    canonicalPayload.put("targetCatalog", catalog);
                    canonicalPayload.put("targetSchema", schema);
                    canonicalPayload.put("targetTable", table);
                    canonicalPayload.put("writeMode", writeMode);
                    canonicalPayload.put("columns", columns);
                    canonicalPayload.put("rows", rows);
                    canonicalPayload.put("rowCount", rows.size());
                    riskLevel = "OVERWRITE".equals(writeMode) ? "HIGH" : "MEDIUM";
                    targetSummary = engine + " · " + writeMode + " · " + fqn + " (" + rows.size() + " 行)";
                    if (title.isEmpty()) {
                        title = "数据入湖[" + writeMode + "]: " + fqn;
                    }
                    sha256 = ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(canonicalPayload));
                }
                else if ("PIPELINE".equals(mode)) {
                    String pipelineId = nonBlank(payloadNode.path("pipelineId").asText(""), "");
                    if (pipelineId.isEmpty()) {
                        throw WorkspaceApiException.badRequest("INVALID_PIPELINE", "缺少接入管道 ID");
                    }
                    Map<String, Object> pipeline = engineeringStore.requirePipeline(user, pipelineId, "EDITOR");
                    String spId = payloadNode.path("servicePrincipalId").asText("").trim();
                    Map<String, Object> sp = principalStore.requireActiveServicePrincipal(user.tenant(), spId);
                    canonicalPayload.put("mode", "PIPELINE");
                    canonicalPayload.put("pipelineId", pipelineId);
                    canonicalPayload.put("connectorType", str(pipeline.get("connectorType")));
                    canonicalPayload.put("targetCid", str(pipeline.get("targetCid")));
                    canonicalPayload.put("targetEngine", str(pipeline.get("targetEngine")));
                    canonicalPayload.put("targetCatalog", str(pipeline.get("targetCatalog")));
                    canonicalPayload.put("targetSchema", str(pipeline.get("targetSchema")));
                    canonicalPayload.put("targetTable", str(pipeline.get("targetTable")));
                    canonicalPayload.put("scheduleCron", str(pipeline.get("scheduleCron")));
                    canonicalPayload.put("servicePrincipalId", str(sp.get("id")));
                    riskLevel = "HIGH";
                    targetSummary = "管道 " + str(pipeline.get("name")) + " → " + str(pipeline.get("targetTable")) + " (SP: " + str(sp.get("oauthClientId")) + ")";
                    if (title.isEmpty()) {
                        title = "入湖管道上线: " + str(pipeline.get("name"));
                    }
                    sha256 = computePipelineSha256(pipeline, str(sp.get("id")));
                }
                else {
                    throw WorkspaceApiException.badRequest("INVALID_INGESTION_MODE", "入湖模式仅支持 FILE_UPLOAD 或 PIPELINE");
                }
            }
            case ApprovalStore.KIND_DATA_EXPORT -> {
                String statementId = nonBlank(payloadNode.path("statementId").asText(""), "");
                if (statementId.isEmpty()) {
                    throw WorkspaceApiException.badRequest("INVALID_STATEMENT", "缺少待导出执行 ID（statementId）");
                }
                String format = nonBlank(payloadNode.path("format").asText(""), "csv").toLowerCase(Locale.ROOT);
                if (!List.of("csv", "tsv", "json").contains(format)) {
                    throw WorkspaceApiException.badRequest("INVALID_FORMAT", "导出格式仅支持 csv / tsv / json");
                }
                String ssoToken = auth.requireUserSsoToken(user);
                ResultReader reader = new ResultReader(user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint());
                Map<String, Object> view = bridge.getSessionView(statementId, reader);
                if (!"SUCCEEDED".equals(str(view.get("status")))) {
                    throw WorkspaceApiException.badRequest("STATEMENT_NOT_READY", "仅已成功完成的查询结果可申请出湖导出");
                }
                long rowCount = view.get("rowCount") instanceof Number n ? n.longValue() : 0L;
                canonicalPayload.put("statementId", statementId);
                canonicalPayload.put("format", format);
                // Hash binds strictly to (statementId, format) so download verification is deterministic
                sha256 = computeExportSha256(statementId, format);
                riskLevel = rowCount > 10_000 ? "HIGH" : "MEDIUM";
                targetSummary = "结果导出 · " + format.toUpperCase(Locale.ROOT) + " · " + rowCount + " 行 (" + statementId + ")";
                if (title.isEmpty()) {
                    title = "数据出湖申请 (" + format.toUpperCase(Locale.ROOT) + ", " + rowCount + " 行)";
                }
            }
            case ApprovalStore.KIND_ETL_RELEASE -> {
                String jobId = nonBlank(payloadNode.path("jobId").asText(""), "");
                if (jobId.isEmpty()) {
                    throw WorkspaceApiException.badRequest("INVALID_JOB", "缺少作业 ID（jobId）");
                }
                Map<String, Object> job = engineeringStore.requirePublishableJob(user, jobId);
                checkedJob = job;
                String spId = payloadNode.path("servicePrincipalId").asText("").trim();
                Map<String, Object> sp = principalStore.requireActiveServicePrincipal(user.tenant(), spId);
                if (gitReleases == null && (payloadNode.has("repositoryId") || payloadNode.has("directory"))) {
                    throw new WorkspaceApiException(503, "GIT_REVIEW_NOT_CONFIGURED", "尚未启用 Git 发布");
                }
                if (gitReleases != null) {
                    GitReleaseService.requireEnabledSchedule(str(job.get("scheduleCron")), Boolean.TRUE.equals(job.get("enabled")),
                            JobAssets.fromObject(job.get("triggerConfig")).hasAssetTrigger());
                    gitReleases.requireAdapter();
                }
                List<Map<String, Object>> checked = preflight.check(user, clientIp, job, gitReleases != null).tasks();
                if (gitReleases != null) {
                    return gitReleases.submit(user, clientIp, reqPid, title.isBlank() ? "作业 " + str(job.get("name")) : title,
                            reason, job, sp, checked, payloadNode);
                }
                preflight.requireHostedTarget(job, str(sp.get("oauthClientId")), checked);
                canonicalPayload.putAll(EtlRelease.snapshot(job, sp, preflight.releaseDagId(), checked));
                sha256 = ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(canonicalPayload));
                riskLevel = "HIGH";
                targetSummary = "作业 " + str(job.get("name")) + " (SP: " + str(sp.get("oauthClientId")) + ")";
                if (title.isEmpty()) {
                    title = "ETL 作业发布: " + str(job.get("name"));
                }
            }
            default -> throw WorkspaceApiException.badRequest("INVALID_APPROVAL_KIND", "不支持的审批类型");
        }

        String canonicalJson = ApprovalStore.canonicalJson(canonicalPayload);
        Map<String, Object> created = approvalStore.create(
                user, kind, title, reason, riskLevel,
                reqPid, targetSummary, canonicalJson, sha256, checkedJob);

        workspaceStore.audit(user.tenant(), user.account(), "APPROVAL_SUBMIT", "approval", str(created.get("id")), clientIp,
                Map.of("kind", kind, "riskLevel", riskLevel, "payloadSha256", sha256),
                reqPid, reqSub, str(created.get("id")));
        notifyExternalOaAsync(created);
        return created;
    }

    public Map<String, Object> decide(AuthenticatedUser admin, String clientIp, String id, boolean approve, String comment)
    {
        Map<String, Object> approver = principalStore.ensureUserPrincipal(admin, defaultOidcIssuer);
        String appPid = str(approver.get("id"));
        String appSub = str(approver.get("oauthSub"));
        Map<String, Object> updated = approvalStore.decide(
                admin, appPid, id, approve, comment, config.enforceSoD(), config.approvalTtlHours());
        workspaceStore.audit(admin.tenant(), admin.account(),
                approve ? "APPROVAL_APPROVE" : "APPROVAL_REJECT",
                "approval", id, clientIp,
                Map.of("kind", str(updated.get("kind")), "status", str(updated.get("status"))),
                appPid, appSub, id);
        return updated;
    }

    public Map<String, Object> withdraw(AuthenticatedUser user, String clientIp, String id)
    {
        Map<String, Object> p = principalStore.ensureUserPrincipal(user, defaultOidcIssuer);
        Map<String, Object> updated = approvalStore.withdraw(user, id);
        workspaceStore.audit(user.tenant(), user.account(), "APPROVAL_WITHDRAW", "approval", id, clientIp,
                Map.of("kind", str(updated.get("kind"))), str(p.get("id")), str(p.get("oauthSub")), id);
        return updated;
    }

    public Map<String, Object> execute(AuthenticatedUser user, String clientIp, String id)
    {
        Map<String, Object> preview = approvalStore.get(user, id);
        String kind = str(preview.get("kind"));
        if (ApprovalStore.KIND_DATA_EXPORT.equals(kind)) {
            if ("EXPIRED".equals(preview.get("status"))) throw ApprovalStore.expired();
            JsonNode payload = WorkspaceJson.MAPPER.valueToTree(preview.get("payload"));
            String stmtId = payload.path("statementId").asText("");
            String fmt = payload.path("format").asText("csv");
            Map<String, Object> out = new LinkedHashMap<>(preview);
            out.put("downloadUrl", "/ws/api/v1/statements/" + stmtId + "/download?format=" + fmt + "&approvalId=" + id);
            return out;
        }

        Map<String, Object> actor = principalStore.ensureUserPrincipal(user, defaultOidcIssuer);
        String actorPid = str(actor.get("id"));
        String actorSub = str(actor.get("oauthSub"));
        Map<String, Object> claimed = approvalStore.claimForExecution(user, id, kind, null, false);
        JsonNode payload = WorkspaceJson.MAPPER.valueToTree(claimed.get("payload"));
        String sha256 = str(claimed.get("payloadSha256"));

        try {
            Map<String, Object> execResult = switch (kind) {
                case ApprovalStore.KIND_TABLE_DDL -> executeApprovedDdl(user, clientIp, payload);
                case ApprovalStore.KIND_DATA_INGESTION -> executeApprovedIngestion(user, clientIp, id, sha256, payload);
                case ApprovalStore.KIND_ETL_RELEASE -> executeApprovedEtlRelease(user, id, sha256, payload);
                default -> throw WorkspaceApiException.badRequest("UNSUPPORTED_KIND", "不支持执行此类型审批");
            };
            Map<String, Object> done = approvalStore.markOutcome(user.tenant(), id, true, execResult);
            workspaceStore.audit(user.tenant(), user.account(), "APPROVAL_EXECUTE", "approval", id, clientIp,
                    Map.of("kind", kind, "status", "EXECUTED", "payloadSha256", sha256),
                    actorPid, actorSub, id);
            return done;
        }
        catch (RuntimeException e) {
            approvalStore.markOutcome(user.tenant(), id, false, Map.of("error", e.getMessage() == null ? "执行失败" : e.getMessage()));
            workspaceStore.audit(user.tenant(), user.account(), "APPROVAL_EXECUTE_FAILED", "approval", id, clientIp,
                    Map.of("kind", kind, "error", e.getMessage() == null ? "" : e.getMessage()),
                    actorPid, actorSub, id);
            throw e;
        }
    }

    /**
     * Enforces export row threshold; if exceeded, atomically claims the provided {@code DATA_EXPORT} approval ticket.
     * Returns the consumed approval ID when a ticket was used, or {@code null} when within the free threshold.
     */
    public String enforceAndConsumeExportGate(AuthenticatedUser user, String statementId, String format, long rowCount, String approvalId)
    {
        if (rowCount <= config.exportFreeRowLimit()) {
            return null;
        }
        if (approvalId == null || approvalId.isBlank()) {
            throw new WorkspaceApiException(
                    403,
                    "EXPORT_APPROVAL_REQUIRED",
                    "本次导出共 " + rowCount + " 行，超过免审阈值（" + config.exportFreeRowLimit() + " 行），请先提交数据出湖审批",
                    Map.of("statementId", statementId, "format", format, "rowCount", rowCount, "freeRowLimit", config.exportFreeRowLimit()));
        }
        String expectedSha = computeExportSha256(statementId, format);
        approvalStore.claimForExecution(user, approvalId.trim(), ApprovalStore.KIND_DATA_EXPORT, expectedSha, true);
        return approvalId.trim();
    }

    public void finishExportApproval(String tenant, String approvalId, boolean succeeded, long exportedRows, String format, String error)
    {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("format", format);
        res.put("exportedRows", exportedRows);
        if (error != null) {
            res.put("error", error);
        }
        approvalStore.markOutcome(tenant, approvalId, succeeded, res);
    }

    public Map<String, Object> handleExternalOaCallback(String signatureHeader, String rawBody)
    {
        if (config.oaWebhookSecret().isBlank()) {
            throw new WorkspaceApiException(503, "OA_CALLBACK_NOT_CONFIGURED", "未配置企业 OA 审批回调密钥");
        }
        verifyHmacSha256(config.oaWebhookSecret(), rawBody, signatureHeader);
        JsonNode body = WorkspaceJson.tryParse(rawBody);
        if (body == null || !body.isObject()) {
            throw WorkspaceApiException.badRequest("INVALID_JSON", "回调体必须是 JSON 对象");
        }
        String approvalId = nonBlank(body.path("approvalId").asText(""), "");
        String externalOaId = nonBlank(body.path("externalOaId").asText(""), "oa-cb");
        String decision = body.path("decision").asText("").trim().toUpperCase(Locale.ROOT);
        if (approvalId.isEmpty() || (!"APPROVE".equals(decision) && !"REJECT".equals(decision))) {
            throw WorkspaceApiException.badRequest("INVALID_CALLBACK", "缺少 approvalId 或 decision（APPROVE/REJECT）");
        }
        return approvalStore.decideFromExternalOa(
                approvalId,
                externalOaId,
                body.path("approverAccount").asText("external-oa"),
                "APPROVE".equals(decision),
                body.path("comment").asText(""),
                config.approvalTtlHours());
    }

    /* ==================== Internal Execution Helpers ==================== */

    private Map<String, Object> executeApprovedDdl(AuthenticatedUser user, String clientIp, JsonNode payload)
    {
        String engine = nonBlank(payload.path("engine").asText(""), "TRINO").toUpperCase(Locale.ROOT);
        String sql = payload.path("sql").asText("");
        String cid = payload.path("cid").asText("");
        String catalog = payload.path("catalog").asText("");
        String schema = payload.path("schema").asText("");
        if ("SPARK".equals(engine)) {
            if (sparkEtl == null || !sparkEtl.isEnabled()) {
                throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置直连 Spark Connect 服务");
            }
            Map<String, Object> spRes = sparkEtl.executeSql(
                    user, sql, schema.isBlank() ? "default" : schema, false, 100, 180,
                    (execId, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "ddl", execId, clientIp, detail));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("engine", "SPARK");
            out.put("status", "SUCCEEDED");
            out.put("execId", spRes.get("id"));
            out.put("durationMs", spRes.getOrDefault("durationMs", 0));
            return out;
        }
        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "受审表变更", cid, "TRINO", catalog, schema, sql, false, 100, 120_000L);
        if (!"SUCCEEDED".equals(exec.status)) {
            String err = exec.error != null ? exec.error.message() : "表变更执行失败";
            throw new WorkspaceApiException(422, "DDL_EXECUTION_FAILED", err);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", "TRINO");
        out.put("status", exec.status);
        out.put("gatewayQueryId", exec.gatewayQueryId);
        out.put("statementId", exec.id);
        return out;
    }

    private Map<String, Object> executeApprovedIngestion(
            AuthenticatedUser user,
            String clientIp,
            String approvalId,
            String sha256,
            JsonNode payload)
    {
        String mode = nonBlank(payload.path("mode").asText(""), "FILE_UPLOAD").toUpperCase(Locale.ROOT);
        if ("PIPELINE".equals(mode)) {
            String pipelineId = payload.path("pipelineId").asText("");
            String spId = payload.path("servicePrincipalId").asText("");
            principalStore.requireActiveServicePrincipal(user.tenant(), spId);
            Map<String, Object> updated = engineeringStore.markPipelineApproved(user.tenant(), pipelineId, approvalId, sha256, spId);
            return Map.of(
                    "mode", "PIPELINE",
                    "pipelineId", pipelineId,
                    "servicePrincipalId", spId,
                    "approvedPayloadSha256", sha256,
                    "status", str(updated.get("status")));
        }

        // FILE_UPLOAD real lakehouse ingestion
        String engine = ingestionOption(payload, "targetEngine", "TRINO", Set.of("TRINO", "SPARK"));
        String cid = payload.path("targetCid").asText("");
        String catalog = payload.path("targetCatalog").asText("");
        String schema = SqlSafetyGuard.requireSafeIdent(payload.path("targetSchema").asText(""), "目标 Schema");
        String table = SqlSafetyGuard.requireSafeIdent(payload.path("targetTable").asText(""), "目标表名");
        String writeMode = ingestionOption(payload, "writeMode", "CREATE", ALLOWED_WRITE_MODES);
        List<Map<String, String>> columns = validateIngestionColumns(payload.get("columns"));
        List<List<String>> rows = validateIngestionRows(payload.get("rows"), columns);
        String fqn = SqlSafetyGuard.buildQualifiedTable(engine, catalog, schema, table);
        List<String> inserts = ingestionInserts(engine, catalog, fqn, writeMode, columns, rows);

        if ("CREATE".equals(writeMode)) {
            runIngestionSql(user, clientIp, engine, cid, catalog, schema, buildCreateTableSql(fqn, columns));
        }
        else if ("OVERWRITE".equals(writeMode) && "TRINO".equals(engine)) {
            // File types can differ from the actual table. Validate the exact statements
            // before truncation. This cannot make separate Trino commits atomic.
            for (String insert : inserts) {
                runIngestionSql(user, clientIp, engine, cid, catalog, schema, VALIDATE_INSERT + insert);
            }
            runIngestionSql(user, clientIp, engine, cid, catalog, schema, "TRUNCATE TABLE " + fqn);
        }
        for (String insert : inserts) {
            runIngestionSql(user, clientIp, engine, cid, catalog, schema, insert);
        }
        return Map.of("mode", "FILE_UPLOAD", "engine", engine, "targetTable", fqn,
                "writeMode", writeMode, "writtenRows", (long) rows.size(), "batches", inserts.size());
    }

    private static List<String> ingestionInserts(String engine, String catalog, String fqn, String writeMode,
            List<Map<String, String>> columns, List<List<String>> rows)
    {
        boolean overwrite = "OVERWRITE".equals(writeMode);
        boolean sparkOverwrite = overwrite && "SPARK".equals(engine);
        // Legacy Spark uploads resolve two-part names in spark_catalog. Never
        // overwrite that fallback table for an approval naming another catalog.
        if (sparkOverwrite && !catalog.isBlank() && !"spark_catalog".equalsIgnoreCase(catalog)) {
            throw WorkspaceApiException.badRequest("INVALID_INGESTION_TARGET", "Spark 覆盖写入仅支持默认目录 spark_catalog");
        }
        // Each Spark overwrite replaces the table, so it must fit one statement.
        int batchSize = sparkOverwrite ? rows.size() : FILE_INGEST_BATCH_SIZE;
        int limit = MAX_INGEST_SQL_CHARS - (overwrite && !sparkOverwrite ? VALIDATE_INSERT.length() : 0);
        List<String> inserts = new ArrayList<>();
        String colList = String.join(", ", columns.stream().map(c -> c.get("name")).toList());
        for (int start = 0; start < rows.size(); start += batchSize) {
            List<List<String>> slice = rows.subList(start, Math.min(start + batchSize, rows.size()));
            StringBuilder insert = new StringBuilder(sparkOverwrite ? "INSERT OVERWRITE TABLE " : "INSERT INTO ").append(fqn)
                    .append(" (").append(colList).append(") VALUES ");
            for (int r = 0; r < slice.size(); r++) {
                if (r > 0) insert.append(", ");
                insert.append('(');
                List<String> rowVals = slice.get(r);
                for (int c = 0; c < columns.size(); c++) {
                    if (c > 0) insert.append(", ");
                    insert.append(formatTypedSqlLiteral(rowVals.get(c), columns.get(c).get("type")));
                }
                insert.append(')');
                if (insert.length() > limit) {
                    throw WorkspaceApiException.badRequest("SQL_TOO_LONG", "文件写入语句超过 524288 个字符，请使用批量入湖管道");
                }
            }
            inserts.add(insert.toString());
        }
        return inserts;
    }

    private Map<String, Object> executeApprovedEtlRelease(AuthenticatedUser user, String approvalId, String sha256, JsonNode payload)
    {
        if (gitReleases != null || payload.has("repositoryId")) throw EtlRelease.approvalRequired();
        String jobId = payload.path("jobId").asText("");
        String spId = payload.path("servicePrincipalId").asText("");
        Map<String, Object> sp = principalStore.requireActiveServicePrincipal(user.tenant(), spId);
        Map<String, Object> job = engineeringStore.requirePublishableJob(user, jobId);
        var release = EtlRelease.verify(approvalId, sha256, payload, job, sp, preflight.releaseDagId());
        preflight.requireHostedTarget(job, release.clientId(), release.tasks());
        engineeringStore.markJobApproved(user, jobId, approvalId, sha256, spId, payload.path("definitionSha256").asText());
        return Map.of(
                "jobId", jobId,
                "servicePrincipalId", spId,
                "approvedApprovalId", approvalId,
                "approvedPayloadSha256", sha256);
    }

    private void runIngestionSql(
            AuthenticatedUser user,
            String clientIp,
            String engine,
            String cid,
            String catalog,
            String schema,
            String sql)
    {
        if ("SPARK".equals(engine)) {
            if (sparkEtl == null || !sparkEtl.isEnabled()) {
                throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置直连 Spark Connect 服务");
            }
            sparkEtl.executeSql(user, sql, schema, false, 100, 120,
                    (execId, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "ingestion", execId, clientIp, detail));
            return;
        }
        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "受审文件入湖", cid, "TRINO", catalog, schema, sql, false, 100, 120_000L, true);
        if (!"SUCCEEDED".equals(exec.status)) {
            String err = exec.error != null ? exec.error.message() : "文件入湖 SQL 执行失败";
            throw new WorkspaceApiException(422, "INGESTION_EXECUTION_FAILED", err);
        }
        if (sql.startsWith(VALIDATE_INSERT) && (exec.totalRows != 1 || !exec.previewRows.equals(List.of(List.of(true))))) {
            throw new WorkspaceApiException(422, "INGESTION_VALIDATION_FAILED", "Trino 未确认写入语句有效，已中止覆盖");
        }
    }

    private void preflightTableWrite(
            AuthenticatedUser user,
            String clientIp,
            String engine,
            String cid,
            String catalog,
            String schema,
            String sql,
            String auditId)
    {
        if ("SPARK".equals(engine)) {
            if (sparkEtl == null) {
                throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置 Spark 授权通道");
            }
            sparkEtl.checkTaskAccess(user.account(), sql, schema.isBlank() ? "default" : schema, false, auditId,
                    (id, detail) -> workspaceStore.audit(user.tenant(), user.account(), "SPARK_AUTHZ", "approval", id, clientIp, detail));
            return;
        }
        String ssoToken = auth.requireUserSsoToken(user);
        ResultReader caller = new ResultReader(user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint());
        bridge.checkTaskAccess(caller, cid, catalog, schema, sql, false);
    }

    private static String ingestionOption(JsonNode payload, String key, String fallback, Set<String> allowed)
    {
        String value = payload.has(key) ? payload.path(key).asText("").trim().toUpperCase(Locale.ROOT) : fallback;
        if (!allowed.contains(value)) {
            throw WorkspaceApiException.badRequest("writeMode".equals(key) ? "INVALID_WRITE_MODE" : "INVALID_ENGINE",
                    key + " 仅支持 " + String.join(" / ", allowed));
        }
        return value;
    }

    private static List<Map<String, String>> validateIngestionColumns(JsonNode colsNode)
    {
        if (colsNode == null || !colsNode.isArray() || colsNode.isEmpty() || colsNode.size() > 100) {
            throw WorkspaceApiException.badRequest("INVALID_COLUMNS", "入湖字段定义不能为空且不超过 100 列");
        }
        List<Map<String, String>> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode c : colsNode) {
            String name = SqlSafetyGuard.requireSafeIdent(c.path("name").asText(""), "字段名");
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw WorkspaceApiException.badRequest("INVALID_COLUMNS", "入湖字段名重复：" + name);
            }
            String type = nonBlank(c.path("type").asText(""), "VARCHAR").toUpperCase(Locale.ROOT);
            if (!ALLOWED_INGEST_TYPES.contains(type)) {
                throw WorkspaceApiException.badRequest("INVALID_COLUMN_TYPE", "不支持的入湖字段类型：" + type);
            }
            out.add(Map.of("name", name, "type", type));
        }
        return out;
    }

    private static List<List<String>> validateIngestionRows(JsonNode rowsNode, List<Map<String, String>> columns)
    {
        if (rowsNode == null || !rowsNode.isArray() || rowsNode.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_ROWS", "入湖数据行不能为空");
        }
        if (rowsNode.size() > MAX_FILE_INGEST_ROWS) {
            throw WorkspaceApiException.badRequest("TOO_MANY_ROWS", "单次小文件入湖上限为 " + MAX_FILE_INGEST_ROWS + " 行，大批量请走批量入湖管道");
        }
        List<List<String>> rows = new ArrayList<>(rowsNode.size());
        int colCount = columns.size();
        for (JsonNode r : rowsNode) {
            if (!r.isArray() || r.size() != colCount) {
                throw WorkspaceApiException.badRequest("INVALID_ROW", "第 " + (rows.size() + 1) + " 行的列数与字段定义不符");
            }
            List<String> cells = new ArrayList<>(colCount);
            for (int i = 0; i < colCount; i++) {
                JsonNode v = r.get(i);
                if (!v.isValueNode() || (v.isTextual() && v.asText().indexOf('\0') >= 0)) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE", "入湖字段必须是标量且不能含空字符");
                }
                String cell = v.isNull() ? null : v.asText();
                // Validate every batch before any DDL, including previously approved uploads.
                try {
                    formatTypedSqlLiteral(cell, columns.get(i).get("type"));
                }
                catch (WorkspaceApiException | DateTimeParseException e) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE",
                            "第 " + (rows.size() + 1) + " 行字段 " + columns.get(i).get("name") + " 不符合 " + columns.get(i).get("type") + " 类型");
                }
                cells.add(cell);
            }
            rows.add(cells);
        }
        return rows;
    }

    private static String buildCreateTableSql(String fqn, List<Map<String, String>> columns)
    {
        String defs = String.join(", ", columns.stream().map(c -> c.get("name") + " " + c.get("type")).toList());
        return "CREATE TABLE IF NOT EXISTS " + fqn + " (" + defs + ")";
    }

    private static String formatTypedSqlLiteral(String raw, String type)
    {
        if (raw == null || raw.isBlank()) {
            return "NULL";
        }
        String val = raw.trim();
        return switch (type) {
            case "BIGINT" -> {
                try {
                    yield Long.toString(Long.parseLong(val));
                }
                catch (NumberFormatException e) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE", "BIGINT 字段值非法：" + val);
                }
            }
            case "DOUBLE" -> {
                try {
                    double d = Double.parseDouble(val);
                    if (!Double.isFinite(d)) {
                        throw WorkspaceApiException.badRequest("INVALID_VALUE", "DOUBLE 字段值非法：" + val);
                    }
                    yield Double.toString(d);
                }
                catch (NumberFormatException e) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE", "DOUBLE 字段值非法：" + val);
                }
            }
            case "BOOLEAN" -> {
                if ("true".equalsIgnoreCase(val) || "1".equals(val)) yield "TRUE";
                if ("false".equalsIgnoreCase(val) || "0".equals(val)) yield "FALSE";
                throw WorkspaceApiException.badRequest("INVALID_VALUE", "BOOLEAN 字段值非法：" + val);
            }
            case "DATE" -> {
                if (!val.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE", "DATE 字段须为 YYYY-MM-DD：" + val);
                }
                LocalDate.parse(val);
                yield "DATE '" + val + "'";
            }
            case "TIMESTAMP" -> {
                if (!val.matches("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?$")) {
                    throw WorkspaceApiException.badRequest("INVALID_VALUE", "TIMESTAMP 格式非法：" + val);
                }
                LocalDateTime.parse(val.replace(' ', 'T'));
                yield "TIMESTAMP '" + val.replace('T', ' ') + "'";
            }
            default -> "'" + val.replace("'", "''") + "'";
        };
    }

    private static String stripCommentsAndTrailingSemicolon(String rawSql)
    {
        if (rawSql == null) {
            return "";
        }
        String s = rawSql
                .replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)--[^\\r\\n]*", " ")
                .trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private void notifyExternalOaAsync(Map<String, Object> approval)
    {
        if (config.oaWebhookUrl().isBlank() || http == null) {
            return;
        }
        try {
            URI uri = OutboundUrlGuard.validate(config.oaWebhookUrl());
            String body = WorkspaceJson.write(Map.of(
                    "approvalId", approval.get("id"),
                    "tenant", approval.get("tenantId"),
                    "kind", approval.get("kind"),
                    "title", approval.get("title"),
                    "riskLevel", approval.get("riskLevel"),
                    "requesterAccount", approval.get("requesterAccount"),
                    "targetSummary", approval.get("targetSummary"),
                    "payloadSha256", approval.get("payloadSha256")));
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!config.oaWebhookSecret().isBlank()) {
                req.header("X-Uqp-Signature", "sha256=" + hmacSha256Hex(config.oaWebhookSecret(), body));
            }
            http.sendAsync(req.build(), HttpResponse.BodyHandlers.discarding())
                    .exceptionally(ex -> {
                        log.warn("External OA webhook notify failed for {}: {}", approval.get("id"), ex.getMessage());
                        return null;
                    });
        }
        catch (RuntimeException e) {
            log.warn("External OA webhook skipped for {}: {}", approval.get("id"), e.getMessage());
        }
    }

    static String hmacSha256Hex(String secret, String body)
    {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void verifyHmacSha256(String secret, String rawBody, String signatureHeader)
    {
        if (signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            throw WorkspaceApiException.unauthorized("INVALID_SIGNATURE", "缺少有效的 X-Uqp-Signature 签名头");
        }
        String expected = "sha256=" + hmacSha256Hex(secret, rawBody == null ? "" : rawBody);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), signatureHeader.getBytes(StandardCharsets.UTF_8))) {
            throw WorkspaceApiException.unauthorized("INVALID_SIGNATURE", "企业 OA 回调签名验证失败");
        }
    }
}
