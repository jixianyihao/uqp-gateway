package io.uqp.workspace.domain.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.QueryProbe;
import io.uqp.workspace.store.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Full-stack Catalog Explorer governance & metadata service (Details, Permissions, History, Lineage, Insights,
 * Quality, Column Profile, and persistent Annotations/Tags/Certification).
 */
public final class CatalogGovernanceService
{
    private static final Logger log = LoggerFactory.getLogger(CatalogGovernanceService.class);
    private static final Duration AUTHZ_TIMEOUT = Duration.ofSeconds(4);
    private static final Pattern WITH_BLOCK = Pattern.compile("(?is)\\bWITH\\s*\\((.*)\\)\\s*$");
    private static final Pattern WITH_PAIR = Pattern.compile("(?s)([A-Za-z0-9_.-]+)\\s*=\\s*('(?:''|[^'])*'|ARRAY\\[[^\\]]*\\]|[^,\\n]+)");

    private final CatalogGovernanceStore store;
    private final WorkspaceStore workspaceStore;
    private final EngineeringStore engineeringStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final String authzUrl;
    private final HttpClient http;

    public CatalogGovernanceService(
            CatalogGovernanceStore store,
            WorkspaceStore workspaceStore,
            EngineeringStore engineeringStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            String authzUrl,
            HttpClient http)
    {
        this.store = store;
        this.workspaceStore = workspaceStore;
        this.engineeringStore = engineeringStore;
        this.auth = auth;
        this.bridge = bridge;
        this.authzUrl = authzUrl == null ? "" : authzUrl.trim().replaceAll("/+$", "");
        this.http = http;
    }

    public List<Map<String, Object>> listAnnotations(AuthenticatedUser user, String cid, String prefix)
    {
        return store.listAnnotations(user.tenant(), cid, prefix);
    }

    public Map<String, Object> upsertAnnotation(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String objectKind,
            String objectFqn,
            String comment,
            Map<String, String> tags,
            String certification)
    {
        String normKind = objectKind == null ? "" : objectKind.trim().toUpperCase(Locale.ROOT);
        String normCert = (certification == null || certification.isBlank()) ? "NONE" : certification.trim().toUpperCase(Locale.ROOT);
        requireGovernanceWriteAccess(user, clientIp, cid, normKind, objectFqn, !"NONE".equals(normCert));
        Map<String, Object> saved = store.upsertAnnotation(
                user.tenant(), user.account(), cid, objectKind, objectFqn, comment, tags, certification);
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "CATALOG_ANNOTATION_UPDATE",
                    String.valueOf(saved.get("objectKind")), String.valueOf(saved.get("objectFqn")), clientIp,
                    Map.of("cid", saved.get("cid"), "certification", saved.get("certification")));
        }
        return saved;
    }

    public Map<String, Object> tableDetails(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        String ssoToken = auth.requireUserSsoToken(user);
        String fqn = safeCatalog + "." + safeSchema + "." + safeTable;
        String quotedFqn = TrinoStatementBridge.quoteTrinoIdent(safeCatalog) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeSchema) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeTable);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("engine", engine == null || engine.isBlank() ? "TRINO" : engine.toUpperCase(Locale.ROOT));
        out.put("catalog", safeCatalog);
        out.put("schema", safeSchema);
        out.put("table", safeTable);
        out.put("fqn", fqn);

        String ddl = "";
        String ddlError = null;
        try {
            QueryProbe ddlProbe = bridge.probeReadOnly(
                    ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                    cid, safeCatalog, safeSchema, "SHOW CREATE TABLE " + quotedFqn, 5);
            if (!ddlProbe.rows().isEmpty() && !ddlProbe.rows().getFirst().isEmpty() && ddlProbe.rows().getFirst().getFirst() != null) {
                ddl = String.valueOf(ddlProbe.rows().getFirst().getFirst());
            }
        }
        catch (WorkspaceApiException ex) {
            if (ex.status() == 401 || ex.status() == 403) {
                throw ex;
            }
            // Retry as SHOW CREATE VIEW for views
            try {
                QueryProbe viewProbe = bridge.probeReadOnly(
                        ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                        cid, safeCatalog, safeSchema, "SHOW CREATE VIEW " + quotedFqn, 5);
                if (!viewProbe.rows().isEmpty() && !viewProbe.rows().getFirst().isEmpty() && viewProbe.rows().getFirst().getFirst() != null) {
                    ddl = String.valueOf(viewProbe.rows().getFirst().getFirst());
                }
            }
            catch (RuntimeException ignored) {
                ddlError = ex.getMessage();
            }
        }

        ParsedDdl parsed = parseCreateTableDdl(ddl);
        Map<String, String> flatProps = new LinkedHashMap<>(parsed.properties());

        // Opportunistically read Iceberg $properties metadata table (silently ignored on non-Iceberg tables)
        boolean iceberg = false;
        try {
            String propsTable = TrinoStatementBridge.quoteTrinoIdent(safeCatalog) + "."
                    + TrinoStatementBridge.quoteTrinoIdent(safeSchema) + "."
                    + TrinoStatementBridge.quoteTrinoIdent(safeTable + "$properties");
            QueryProbe propProbe = bridge.probeReadOnly(
                    ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                    cid, safeCatalog, safeSchema, "SELECT key, value FROM " + propsTable + " LIMIT 200", 200);
            if (!propProbe.rows().isEmpty()) {
                iceberg = true;
                for (List<Object> row : propProbe.rows()) {
                    if (row.size() >= 2 && row.get(0) != null) {
                        flatProps.put(String.valueOf(row.get(0)), row.get(1) == null ? "" : String.valueOf(row.get(1)));
                    }
                }
            }
        }
        catch (RuntimeException ignored) {
            // Non-Iceberg connector or table without $properties
        }

        String tableFormat = parsed.format();
        if (iceberg) {
            tableFormat = flatProps.getOrDefault("write.format.default", "ICEBERG").toUpperCase(Locale.ROOT);
            if (!tableFormat.contains("ICEBERG")) {
                tableFormat = "ICEBERG (" + tableFormat + ")";
            }
        }
        String storageLocation = flatProps.getOrDefault("location",
                flatProps.getOrDefault("external_location", parsed.location()));

        out.put("tableType", parsed.tableType());
        out.put("format", tableFormat.isBlank() ? "TRINO" : tableFormat);
        out.put("iceberg", iceberg);
        out.put("storageLocation", storageLocation);
        out.put("ddl", ddl);
        if (ddlError != null) {
            out.put("ddlError", ddlError);
        }
        out.put("propertyGroups", groupProperties(flatProps));
        out.put("properties", flatProps);

        String permName = resolvePermissionName(user, ssoToken, clientIp, cid, safeCatalog);
        out.put("permissionName", permName);
        return out;
    }

    public Map<String, Object> tablePermissions(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        String ssoToken = auth.requireUserSsoToken(user);
        String fqn = safeCatalog + "." + safeSchema + "." + safeTable;
        String permName = resolvePermissionName(user, ssoToken, clientIp, cid, safeCatalog);

        Map<String, Object> effective = bridge.checkTableReadWrite(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                cid, safeCatalog, safeSchema, safeTable);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("fqn", fqn);
        out.put("permissionName", permName);
        out.put("account", user.account());
        out.put("canRead", Boolean.TRUE.equals(effective.get("canRead")));
        out.put("canWrite", Boolean.TRUE.equals(effective.get("canWrite")));
        if (effective.containsKey("readReason")) {
            out.put("readReason", effective.get("readReason"));
        }
        if (effective.containsKey("writeReason")) {
            out.put("writeReason", effective.get("writeReason"));
        }

        boolean authzConfigured = !authzUrl.isBlank();
        out.put("authzConfigured", authzConfigured);
        List<String> userRoles = new ArrayList<>();
        List<Map<String, Object>> grants = new ArrayList<>();
        String authzNote = "";

        if (authzConfigured && http != null) {
            try {
                userRoles = fetchAuthzUserRoles(user.account());
                Set<String> roleSet = new LinkedHashSet<>(userRoles);
                Map<String, List<String>> tableGrants = fetchAuthzTableGrants(permName, safeSchema, safeTable);
                for (String role : tableGrants.getOrDefault("read", List.of())) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("principal", role);
                    row.put("principalType", "DATA_ROLE");
                    row.put("privilege", "SELECT (READ)");
                    row.put("object", fqn);
                    row.put("matched", roleSet.contains(role));
                    grants.add(row);
                }
                for (String role : tableGrants.getOrDefault("write", List.of())) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("principal", role);
                    row.put("principalType", "DATA_ROLE");
                    row.put("privilege", "MODIFY (WRITE)");
                    row.put("object", fqn);
                    row.put("matched", roleSet.contains(role));
                    grants.add(row);
                }
            }
            catch (Exception e) {
                log.warn("Failed fetching enterprise AuthZ grant details for {}: {}", fqn, e.getMessage());
                authzNote = "企业权限中心角色明细查询暂不可用（" + e.getMessage() + "），当前有效读写权已通过网关实时校验。";
            }
        }
        else {
            authzNote = "工作台未配置直连 UQP_AUTHZ_URL，当前有效读写权限已通过分析网关实时校验；配置 UQP_AUTHZ_URL 后可查看该表在企业权限中心绑定的全量数据角色清单。";
        }

        out.put("userRoles", userRoles);
        out.put("grants", grants);
        if (!authzNote.isBlank()) {
            out.put("note", authzNote);
        }
        return out;
    }

    public Map<String, Object> tableHistory(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        String ssoToken = auth.requireUserSsoToken(user);
        String fqn = safeCatalog + "." + safeSchema + "." + safeTable;
        String quotedFqn = TrinoStatementBridge.quoteTrinoIdent(safeCatalog) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeSchema) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeTable);

        List<Map<String, Object>> snapshots = new ArrayList<>();
        boolean snapshotsSupported = false;
        String snapshotsHint = "";
        try {
            String snapTable = TrinoStatementBridge.quoteTrinoIdent(safeCatalog) + "."
                    + TrinoStatementBridge.quoteTrinoIdent(safeSchema) + "."
                    + TrinoStatementBridge.quoteTrinoIdent(safeTable + "$snapshots");
            QueryProbe probe = bridge.probeReadOnly(
                    ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                    cid, safeCatalog, safeSchema,
                    "SELECT snapshot_id, parent_id, committed_at, operation, summary FROM " + snapTable + " ORDER BY committed_at DESC LIMIT 100",
                    100);
            snapshotsSupported = true;
            for (List<Object> row : probe.rows()) {
                if (row.isEmpty() || row.get(0) == null) {
                    continue;
                }
                String snapId = String.valueOf(row.get(0));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", "snap-" + snapId);
                item.put("source", "ICEBERG_SNAPSHOT");
                item.put("version", snapId);
                item.put("parentVersion", row.size() > 1 && row.get(1) != null ? String.valueOf(row.get(1)) : null);
                item.put("timestamp", row.size() > 2 && row.get(2) != null ? String.valueOf(row.get(2)) : "");
                item.put("operation", row.size() > 3 && row.get(3) != null ? String.valueOf(row.get(3)).toUpperCase(Locale.ROOT) : "COMMIT");
                item.put("user", "Iceberg Engine");
                item.put("metrics", row.size() > 4 ? parseSummaryValue(row.get(4)) : Map.of());
                item.put("timeTravelSql", "SELECT *\nFROM " + quotedFqn + " FOR VERSION AS OF " + snapId + "\nLIMIT 100;\n");
                snapshots.add(item);
            }
        }
        catch (WorkspaceApiException ex) {
            if (ex.status() == 401 || ex.status() == 403) {
                throw ex;
            }
            snapshotsHint = "当前数据源或表格式不支持 Iceberg $snapshots 快照元表（适用于 Iceberg 湖仓表），下方展示工作台 DDL 变更与审批历史。";
        }
        catch (RuntimeException ex) {
            snapshotsHint = "当前数据源或表格式不支持 Iceberg $snapshots 快照元表，下方展示工作台 DDL 变更与审批历史。";
        }

        List<Map<String, Object>> governanceEvents = new ArrayList<>();
        if (store != null) {
            for (Map<String, Object> ap : store.listTableApprovals(user.tenant(), safeCatalog, safeSchema, safeTable)) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("id", ap.get("id"));
                ev.put("source", "GOVERNANCE_APPROVAL");
                ev.put("version", ap.get("id"));
                ev.put("timestamp", ap.get("executedAt") != null ? ap.get("executedAt") : ap.get("createdAt"));
                ev.put("operation", String.valueOf(ap.get("kind")));
                ev.put("title", ap.get("title"));
                ev.put("status", ap.get("status"));
                ev.put("user", ap.get("requester"));
                ev.put("approver", ap.get("approver"));
                ev.put("riskLevel", ap.get("riskLevel"));
                ev.put("targetSummary", ap.get("targetSummary"));
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = ap.get("payload") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                if (payload.containsKey("sql")) {
                    ev.put("sql", payload.get("sql"));
                }
                governanceEvents.add(ev);
            }
        }

        List<Map<String, Object>> combined = new ArrayList<>(snapshots.size() + governanceEvents.size());
        combined.addAll(snapshots);
        combined.addAll(governanceEvents);
        combined.sort((a, b) -> String.valueOf(b.getOrDefault("timestamp", ""))
                .compareTo(String.valueOf(a.getOrDefault("timestamp", ""))));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("fqn", fqn);
        out.put("snapshotsSupported", snapshotsSupported);
        out.put("snapshotCount", snapshots.size());
        out.put("governanceCount", governanceEvents.size());
        if (!snapshotsHint.isBlank()) {
            out.put("snapshotsHint", snapshotsHint);
        }
        out.put("events", combined);
        return out;
    }

    public Map<String, Object> tableLineage(AuthenticatedUser user, String cid, String catalog, String schema, String table)
    {
        return tableLineage(user, "", cid, catalog, schema, table);
    }

    public Map<String, Object> tableLineage(AuthenticatedUser user, String clientIp, String cid, String catalog, String schema, String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        requireTableReadAccess(user, clientIp, cid, safeCatalog, safeSchema, safeTable);
        String targetFqn = (safeCatalog + "." + safeSchema + "." + safeTable).toLowerCase(Locale.ROOT);
        boolean admin = user.identity().canAdministerTenant();

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> edgeKeys = new LinkedHashSet<>();
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> itemKeys = new LinkedHashSet<>();

        String centerId = "table:" + targetFqn;
        nodes.put(centerId, Map.of(
                "id", centerId, "label", safeTable, "fqn", targetFqn, "assetType", "TABLE", "direction", "CENTER"));

        // 1. Visible Jobs (strictly scoped via EngineeringStore.listJobs(user))
        if (engineeringStore != null) {
            for (Map<String, Object> job : engineeringStore.listJobs(user)) {
                String jobId = String.valueOf(job.get("id"));
                String jobName = String.valueOf(job.getOrDefault("name", jobId));
                String owner = String.valueOf(job.getOrDefault("owner", ""));
                String lastAct = String.valueOf(job.getOrDefault("lastRunAt", job.getOrDefault("updatedAt", "")));
                // 1a. Authoritative Airflow 3 Asset declarations (inputs -> triggers job -> outputs)
                JobAssets.Spec assetSpec = JobAssets.Spec.EMPTY;
                try {
                    assetSpec = JobAssets.fromObject(job.get("triggerConfig"));
                }
                catch (RuntimeException ignored) {}
                if (assetSpec.hasAssets()) {
                    boolean producesTarget = assetSpec.outputs().stream()
                            .anyMatch(o -> SqlTableReferenceExtractor.matchesTable(o, safeCatalog, safeSchema, safeTable));
                    boolean consumesTarget = assetSpec.inputs().stream()
                            .anyMatch(i -> SqlTableReferenceExtractor.matchesTable(i, safeCatalog, safeSchema, safeTable));
                    if (producesTarget) {
                        String jNode = "job:" + jobId;
                        addLineageEntity(nodes, items, itemKeys, jNode, jobName, "UPSTREAM", "JOB", owner, lastAct, jobId, targetFqn, false);
                        addEdge(edges, edgeKeys, jNode, centerId, "ASSET_PRODUCES");
                        for (String up : assetSpec.inputs()) {
                            if (!SqlTableReferenceExtractor.matchesTable(up, safeCatalog, safeSchema, safeTable)) {
                                String tNode = "table:" + up;
                                addLineageEntity(nodes, items, itemKeys, tNode, shortName(up), "UPSTREAM", "TABLE", "", lastAct, up, up, false);
                                addEdge(edges, edgeKeys, tNode, jNode, "ASSET_TRIGGERS");
                            }
                        }
                    }
                    if (consumesTarget) {
                        String jNode = "job:" + jobId;
                        addLineageEntity(nodes, items, itemKeys, jNode, jobName, "DOWNSTREAM", "JOB", owner, lastAct, jobId, targetFqn, false);
                        addEdge(edges, edgeKeys, centerId, jNode, "ASSET_TRIGGERS");
                        for (String down : assetSpec.outputs()) {
                            if (!SqlTableReferenceExtractor.matchesTable(down, safeCatalog, safeSchema, safeTable)) {
                                String tNode = "table:" + down;
                                addLineageEntity(nodes, items, itemKeys, tNode, shortName(down), "DOWNSTREAM", "TABLE", "", lastAct, down, down, false);
                                addEdge(edges, edgeKeys, jNode, tNode, "ASSET_PRODUCES");
                            }
                        }
                    }
                }
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tasks = job.get("tasks") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
                for (Map<String, Object> t : tasks) {
                    String sql = t.get("sql") == null ? "" : String.valueOf(t.get("sql"));
                    String tCat = t.get("catalog") == null ? safeCatalog : String.valueOf(t.get("catalog"));
                    String tSch = t.get("schema") == null ? "" : String.valueOf(t.get("schema"));
                    var refs = SqlTableReferenceExtractor.extract(sql, tCat, tSch);
                    boolean readsTarget = refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable));
                    boolean writesTarget = refs.writes().stream().anyMatch(w -> SqlTableReferenceExtractor.matchesTable(w, safeCatalog, safeSchema, safeTable));
                    if (writesTarget) {
                        String jNode = "job:" + jobId;
                        addLineageEntity(nodes, items, itemKeys, jNode, jobName, "UPSTREAM", "JOB", owner, lastAct, jobId, targetFqn, false);
                        addEdge(edges, edgeKeys, jNode, centerId, "WRITES");
                        for (String up : refs.reads()) {
                            if (!SqlTableReferenceExtractor.matchesTable(up, safeCatalog, safeSchema, safeTable)) {
                                String tNode = "table:" + up;
                                addLineageEntity(nodes, items, itemKeys, tNode, shortName(up), "UPSTREAM", "TABLE", "", lastAct, up, up, false);
                                addEdge(edges, edgeKeys, tNode, jNode, "READS");
                            }
                        }
                    }
                    if (readsTarget) {
                        String jNode = "job:" + jobId;
                        addLineageEntity(nodes, items, itemKeys, jNode, jobName, "DOWNSTREAM", "JOB", owner, lastAct, jobId, targetFqn, false);
                        addEdge(edges, edgeKeys, centerId, jNode, "READS");
                        for (String down : refs.writes()) {
                            if (!SqlTableReferenceExtractor.matchesTable(down, safeCatalog, safeSchema, safeTable)) {
                                String tNode = "table:" + down;
                                addLineageEntity(nodes, items, itemKeys, tNode, shortName(down), "DOWNSTREAM", "TABLE", "", lastAct, down, down, false);
                                addEdge(edges, edgeKeys, jNode, tNode, "WRITES");
                            }
                        }
                    }
                }
            }
        }

        // 2. Prep Flows
        for (Map<String, Object> flow : store.listTenantPrepFlows(user.tenant())) {
            String flowId = String.valueOf(flow.get("id"));
            String flowName = String.valueOf(flow.getOrDefault("name", flowId));
            String srcFqn = joinFqn(flow.get("sourceCatalog"), flow.get("sourceSchema"), flow.get("sourceTable"));
            String compiled = String.valueOf(flow.getOrDefault("compiledSql", ""));
            var refs = SqlTableReferenceExtractor.extract(compiled, String.valueOf(flow.getOrDefault("sourceCatalog", "")), String.valueOf(flow.getOrDefault("sourceSchema", "")));
            boolean readsTarget = SqlTableReferenceExtractor.matchesTable(srcFqn, safeCatalog, safeSchema, safeTable)
                    || refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable));
            boolean writesTarget = refs.writes().stream().anyMatch(w -> SqlTableReferenceExtractor.matchesTable(w, safeCatalog, safeSchema, safeTable));
            String owner = String.valueOf(flow.getOrDefault("owner", ""));
            String updatedAt = String.valueOf(flow.getOrDefault("updatedAt", ""));
            if (readsTarget) {
                String pNode = "prep:" + flowId;
                addLineageEntity(nodes, items, itemKeys, pNode, flowName, "DOWNSTREAM", "PIPELINE", owner, updatedAt, flowId, srcFqn, false);
                addEdge(edges, edgeKeys, centerId, pNode, "READS");
            }
            if (writesTarget) {
                String pNode = "prep:" + flowId;
                addLineageEntity(nodes, items, itemKeys, pNode, flowName, "UPSTREAM", "PIPELINE", owner, updatedAt, flowId, targetFqn, false);
                addEdge(edges, edgeKeys, pNode, centerId, "WRITES");
            }
        }

        // 3. Ingestion Pipelines
        for (Map<String, Object> pipe : store.listTenantIngestionPipelines(user.tenant())) {
            String pipeId = String.valueOf(pipe.get("id"));
            String pipeName = String.valueOf(pipe.getOrDefault("name", pipeId));
            String dstFqn = joinFqn(pipe.get("targetCatalog"), pipe.get("targetSchema"), pipe.get("targetTable"));
            if (SqlTableReferenceExtractor.matchesTable(dstFqn, safeCatalog, safeSchema, safeTable)) {
                String iNode = "ingestion:" + pipeId;
                addLineageEntity(nodes, items, itemKeys, iNode, pipeName, "UPSTREAM", "PIPELINE",
                        String.valueOf(pipe.getOrDefault("owner", "")),
                        String.valueOf(pipe.getOrDefault("updatedAt", "")),
                        pipeId, dstFqn, false);
                addEdge(edges, edgeKeys, iNode, centerId, "INGESTS");
            }
        }

        // 4. Saved Queries (ACL-scoped)
        Set<String> matchedQueryIds = new LinkedHashSet<>();
        for (Map<String, Object> q : store.listTenantSavedQueries(user.tenant(), user.account(), admin)) {
            var refs = SqlTableReferenceExtractor.extract(
                    String.valueOf(q.getOrDefault("sql", "")),
                    String.valueOf(q.getOrDefault("catalog", "")),
                    String.valueOf(q.getOrDefault("schema", "")));
            if (refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))) {
                String qid = String.valueOf(q.get("id"));
                matchedQueryIds.add(qid);
                String qNode = "query:" + qid;
                addLineageEntity(nodes, items, itemKeys, qNode, String.valueOf(q.getOrDefault("name", qid)),
                        "DOWNSTREAM", "QUERY", String.valueOf(q.getOrDefault("owner", "")),
                        String.valueOf(q.getOrDefault("updatedAt", "")), qid, targetFqn, false);
                addEdge(edges, edgeKeys, centerId, qNode, "QUERIES");
            }
        }

        // 5. Notebooks (ACL-scoped)
        for (Map<String, Object> row : store.listTenantNotebooksWithCells(user.tenant(), user.account(), admin)) {
            String cellSql = row.get("cellSql") == null ? "" : String.valueOf(row.get("cellSql"));
            if (cellSql.isBlank()) {
                continue;
            }
            String cCat = nonBlank(row.get("cellCatalog"), row.get("defaultCatalog"));
            String cSch = nonBlank(row.get("cellSchema"), row.get("defaultSchema"));
            var refs = SqlTableReferenceExtractor.extract(cellSql, cCat, cSch);
            if (refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))) {
                String nid = String.valueOf(row.get("id"));
                String nNode = "notebook:" + nid;
                addLineageEntity(nodes, items, itemKeys, nNode, String.valueOf(row.getOrDefault("name", nid)),
                        "DOWNSTREAM", "NOTEBOOK", String.valueOf(row.getOrDefault("owner", "")),
                        String.valueOf(row.getOrDefault("updatedAt", "")), nid, targetFqn, false);
                addEdge(edges, edgeKeys, centerId, nNode, "READS");
            }
        }

        // 6. Dashboards (ACL-scoped)
        for (Map<String, Object> row : store.listTenantDashboardsWithWidgets(user.tenant(), user.account(), admin)) {
            String sql = row.get("sql") == null ? "" : String.valueOf(row.get("sql"));
            String qid = row.get("queryId") == null ? "" : String.valueOf(row.get("queryId"));
            boolean viaQuery = !qid.isBlank() && matchedQueryIds.contains(qid);
            boolean viaSql = !sql.isBlank() && SqlTableReferenceExtractor.extract(sql,
                    String.valueOf(row.getOrDefault("catalog", "")),
                    String.valueOf(row.getOrDefault("schema", ""))).reads().stream()
                    .anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable));
            if (viaQuery || viaSql) {
                String did = String.valueOf(row.get("id"));
                String dNode = "dashboard:" + did;
                addLineageEntity(nodes, items, itemKeys, dNode, String.valueOf(row.getOrDefault("name", did)),
                        "DOWNSTREAM", "DASHBOARD", String.valueOf(row.getOrDefault("owner", "")),
                        String.valueOf(row.getOrDefault("updatedAt", "")), did, targetFqn, false);
                addEdge(edges, edgeKeys, centerId, dNode, "VISUALIZES");
            }
        }

        // 7. External Lineage
        for (Map<String, Object> ext : store.listExternalLineage(user.tenant(), cid, targetFqn)) {
            String eid = String.valueOf(ext.get("id"));
            String dir = String.valueOf(ext.get("direction"));
            String eNode = "external:" + eid;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", eid);
            item.put("nodeId", eNode);
            item.put("name", ext.get("name"));
            item.put("direction", dir);
            item.put("assetType", "EXTERNAL");
            item.put("systemType", ext.get("systemType"));
            item.put("entityType", ext.get("entityType"));
            item.put("url", ext.get("url"));
            item.put("description", ext.get("description"));
            item.put("owner", ext.get("createdBy"));
            item.put("lastActivity", ext.get("createdAt"));
            item.put("removable", true);
            items.add(item);
            nodes.put(eNode, Map.of(
                    "id", eNode, "label", String.valueOf(ext.get("name")), "fqn", String.valueOf(ext.getOrDefault("systemType", "EXTERNAL")),
                    "assetType", "EXTERNAL", "direction", dir));
            if ("UPSTREAM".equals(dir)) {
                addEdge(edges, edgeKeys, eNode, centerId, "EXTERNAL_SOURCE");
            }
            else {
                addEdge(edges, edgeKeys, centerId, eNode, "EXTERNAL_SINK");
            }
        }

        Map<String, Long> impact = new LinkedHashMap<>();
        impact.put("upstreamCount", items.stream().filter(i -> "UPSTREAM".equals(i.get("direction"))).count());
        impact.put("downstreamCount", items.stream().filter(i -> "DOWNSTREAM".equals(i.get("direction"))).count());
        impact.put("downstreamTables", items.stream().filter(i -> "DOWNSTREAM".equals(i.get("direction")) && "TABLE".equals(i.get("assetType"))).count());
        impact.put("downstreamJobs", items.stream().filter(i -> "DOWNSTREAM".equals(i.get("direction")) && ("JOB".equals(i.get("assetType")) || "PIPELINE".equals(i.get("assetType")))).count());
        impact.put("downstreamDashboards", items.stream().filter(i -> "DOWNSTREAM".equals(i.get("direction")) && "DASHBOARD".equals(i.get("assetType"))).count());
        impact.put("downstreamQueries", items.stream().filter(i -> "DOWNSTREAM".equals(i.get("direction")) && ("QUERY".equals(i.get("assetType")) || "NOTEBOOK".equals(i.get("assetType")))).count());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("fqn", targetFqn);
        out.put("items", items);
        out.put("nodes", new ArrayList<>(nodes.values()));
        out.put("edges", edges);
        out.put("impact", impact);
        return out;
    }

    public Map<String, Object> addExternalLineage(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String tableFqn,
            JsonNode body)
    {
        requireGovernanceWriteAccess(user, clientIp, cid, "TABLE", tableFqn, false);
        Map<String, Object> created = store.addExternalLineage(
                user.tenant(),
                user.account(),
                cid,
                tableFqn,
                body.path("direction").asText("DOWNSTREAM"),
                body.path("name").asText(""),
                body.path("systemType").asText("EXTERNAL"),
                body.path("entityType").asText("DATASET"),
                body.path("url").asText(""),
                body.path("description").asText(""));
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "CATALOG_EXTERNAL_LINEAGE_ADD",
                    "TABLE", tableFqn, clientIp, Map.of("id", created.get("id"), "direction", created.get("direction")));
        }
        return created;
    }

    public void deleteExternalLineage(AuthenticatedUser user, String clientIp, String id)
    {
        boolean deleted = store.deleteExternalLineage(user.tenant(), user.account(), user.identity().canAdministerTenant(), id);
        if (!deleted) {
            throw WorkspaceApiException.notFound("未找到外部血缘记录或无删除权限");
        }
        if (workspaceStore != null) {
            workspaceStore.audit(user.tenant(), user.account(), "CATALOG_EXTERNAL_LINEAGE_DELETE",
                    "EXTERNAL_LINEAGE", id, clientIp, Map.of());
        }
    }

    public Map<String, Object> tableInsights(AuthenticatedUser user, String cid, String catalog, String schema, String table)
    {
        return tableInsights(user, "", cid, catalog, schema, table);
    }

    public Map<String, Object> tableInsights(AuthenticatedUser user, String clientIp, String cid, String catalog, String schema, String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        requireTableReadAccess(user, clientIp, cid, safeCatalog, safeSchema, safeTable);
        String targetFqn = (safeCatalog + "." + safeSchema + "." + safeTable).toLowerCase(Locale.ROOT);
        boolean admin = user.identity().canAdministerTenant();
        Set<String> visibleSavedQueryIds = new LinkedHashSet<>();
        if (!admin) {
            for (Map<String, Object> q : store.listTenantSavedQueries(user.tenant(), user.account(), false)) {
                visibleSavedQueryIds.add(String.valueOf(q.get("id")));
            }
        }

        // Prepare 30-day date buckets
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Map<String, Integer> dailyBuckets = new TreeMap<>();
        for (int i = 29; i >= 0; i--) {
            dailyBuckets.put(today.minusDays(i).toString(), 0);
        }

        Map<String, Integer> userCounts = new HashMap<>();
        Map<String, String> userLastSeen = new HashMap<>();
        Map<String, Integer> joinedCounts = new HashMap<>();
        Map<String, Map<String, Object>> queryAgg = new LinkedHashMap<>();
        int totalRuns = 0;

        for (Map<String, Object> ex : store.listRecentExecutionsForTable(user.tenant(), safeSchema, safeTable, 30)) {
            String sql = String.valueOf(ex.getOrDefault("sql", ""));
            var refs = SqlTableReferenceExtractor.extract(
                    sql, String.valueOf(ex.getOrDefault("catalog", "")), String.valueOf(ex.getOrDefault("schema", "")));
            boolean touched = refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))
                    || refs.writes().stream().anyMatch(w -> SqlTableReferenceExtractor.matchesTable(w, safeCatalog, safeSchema, safeTable));
            if (!touched) {
                continue;
            }
            totalRuns++;
            String startedAt = String.valueOf(ex.getOrDefault("startedAt", ""));
            if (startedAt.length() >= 10) {
                String day = startedAt.substring(0, 10);
                dailyBuckets.computeIfPresent(day, (k, v) -> v + 1);
            }
            String acc = String.valueOf(ex.getOrDefault("account", ""));
            if (!acc.isBlank()) {
                userCounts.merge(acc, 1, Integer::sum);
                userLastSeen.putIfAbsent(acc, startedAt);
            }
            for (String other : refs.reads()) {
                if (!SqlTableReferenceExtractor.matchesTable(other, safeCatalog, safeSchema, safeTable)) {
                    joinedCounts.merge(other, 1, Integer::sum);
                }
            }
            String qidText = ex.get("queryId") == null ? "" : String.valueOf(ex.get("queryId")).trim();
            boolean canSeeSql = admin || user.account().equals(acc)
                    || (!qidText.isEmpty() && visibleSavedQueryIds.contains(qidText));
            String displaySql = canSeeSql ? sql : "-- 即席查询 SQL 仅对查询发起人或租户管理员可见";
            String normSql = sql.replaceAll("\\s+", " ").trim();
            String qKey = !qidText.isEmpty()
                    ? "id:" + qidText
                    : (canSeeSql ? "sql:" + normSql.substring(0, Math.min(180, normSql.length()))
                    : "redacted:" + acc + ":" + Integer.toHexString(normSql.hashCode()));
            Map<String, Object> qa = queryAgg.computeIfAbsent(qKey, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("queryId", ex.get("queryId"));
                m.put("name", nonBlank(ex.get("queryName"), "即席查询"));
                m.put("sql", displaySql);
                m.put("runCount", 0);
                m.put("totalDurationMs", 0L);
                m.put("lastRunAt", startedAt);
                m.put("lastAccount", acc);
                return m;
            });
            qa.put("runCount", ((Number) qa.get("runCount")).intValue() + 1);
            qa.put("totalDurationMs", ((Number) qa.get("totalDurationMs")).longValue() + ((Number) ex.getOrDefault("durationMs", 0L)).longValue());
        }

        List<Map<String, Object>> dailyUsage = new ArrayList<>();
        dailyBuckets.forEach((d, c) -> dailyUsage.add(Map.of("date", d, "count", c)));

        List<Map<String, Object>> frequentUsers = userCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(8)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("account", e.getKey());
                    m.put("queryCount", e.getValue());
                    m.put("lastRunAt", userLastSeen.getOrDefault(e.getKey(), ""));
                    return m;
                }).toList();

        List<Map<String, Object>> frequentJoined = joinedCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(8)
                .map(e -> Map.<String, Object>of("tableFqn", e.getKey(), "name", shortName(e.getKey()), "joinCount", e.getValue()))
                .toList();

        List<Map<String, Object>> frequentQueries = queryAgg.values().stream()
                .sorted(Comparator.comparingInt((Map<String, Object> m) -> ((Number) m.get("runCount")).intValue()).reversed())
                .limit(10)
                .map(m -> {
                    int rc = ((Number) m.get("runCount")).intValue();
                    long totalDur = ((Number) m.get("totalDurationMs")).longValue();
                    Map<String, Object> row = new LinkedHashMap<>(m);
                    row.put("avgDurationMs", rc > 0 ? totalDur / rc : 0L);
                    row.remove("totalDurationMs");
                    return row;
                }).toList();

        // Linked dashboards and notebooks via ACL-scoped store
        List<Map<String, Object>> dashboards = new ArrayList<>();
        Set<String> seenDash = new LinkedHashSet<>();
        for (Map<String, Object> row : store.listTenantDashboardsWithWidgets(user.tenant(), user.account(), admin)) {
            String did = String.valueOf(row.get("id"));
            if (seenDash.contains(did)) {
                continue;
            }
            String sql = row.get("sql") == null ? "" : String.valueOf(row.get("sql"));
            if (!sql.isBlank() && SqlTableReferenceExtractor.extract(sql,
                    String.valueOf(row.getOrDefault("catalog", "")),
                    String.valueOf(row.getOrDefault("schema", ""))).reads().stream()
                    .anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))) {
                seenDash.add(did);
                dashboards.add(Map.of(
                        "id", did,
                        "name", String.valueOf(row.getOrDefault("name", did)),
                        "owner", String.valueOf(row.getOrDefault("owner", "")),
                        "updatedAt", String.valueOf(row.getOrDefault("updatedAt", ""))));
            }
        }

        List<Map<String, Object>> notebooks = new ArrayList<>();
        Set<String> seenNb = new LinkedHashSet<>();
        for (Map<String, Object> row : store.listTenantNotebooksWithCells(user.tenant(), user.account(), admin)) {
            String nid = String.valueOf(row.get("id"));
            if (seenNb.contains(nid)) {
                continue;
            }
            String sql = row.get("cellSql") == null ? "" : String.valueOf(row.get("cellSql"));
            if (!sql.isBlank() && SqlTableReferenceExtractor.extract(sql,
                    nonBlank(row.get("cellCatalog"), row.get("defaultCatalog")),
                    nonBlank(row.get("cellSchema"), row.get("defaultSchema"))).reads().stream()
                    .anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))) {
                seenNb.add(nid);
                notebooks.add(Map.of(
                        "id", nid,
                        "name", String.valueOf(row.getOrDefault("name", nid)),
                        "owner", String.valueOf(row.getOrDefault("owner", "")),
                        "updatedAt", String.valueOf(row.getOrDefault("updatedAt", ""))));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("fqn", targetFqn);
        out.put("totalQueries30d", totalRuns);
        out.put("dailyUsage", dailyUsage);
        out.put("frequentUsers", frequentUsers);
        out.put("frequentDashboards", dashboards);
        out.put("frequentNotebooks", notebooks);
        out.put("frequentJoinedTables", frequentJoined);
        out.put("frequentQueries", frequentQueries);
        return out;
    }

    public Map<String, Object> tableQuality(AuthenticatedUser user, String cid, String catalog, String schema, String table)
    {
        return tableQuality(user, "", cid, catalog, schema, table);
    }

    public Map<String, Object> tableQuality(AuthenticatedUser user, String clientIp, String cid, String catalog, String schema, String table)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        requireTableReadAccess(user, clientIp, cid, safeCatalog, safeSchema, safeTable);
        String targetFqn = (safeCatalog + "." + safeSchema + "." + safeTable).toLowerCase(Locale.ROOT);

        List<Map<String, Object>> linkedFlows = new ArrayList<>();
        Set<String> matchedFlowIds = new LinkedHashSet<>();
        for (Map<String, Object> flow : store.listTenantPrepFlows(user.tenant())) {
            String srcFqn = joinFqn(flow.get("sourceCatalog"), flow.get("sourceSchema"), flow.get("sourceTable"));
            String compiled = String.valueOf(flow.getOrDefault("compiledSql", ""));
            var refs = SqlTableReferenceExtractor.extract(compiled,
                    String.valueOf(flow.getOrDefault("sourceCatalog", "")),
                    String.valueOf(flow.getOrDefault("sourceSchema", "")));
            boolean related = SqlTableReferenceExtractor.matchesTable(srcFqn, safeCatalog, safeSchema, safeTable)
                    || refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))
                    || refs.writes().stream().anyMatch(w -> SqlTableReferenceExtractor.matchesTable(w, safeCatalog, safeSchema, safeTable));
            if (related) {
                String fid = String.valueOf(flow.get("id"));
                matchedFlowIds.add(fid);
                linkedFlows.add(Map.of(
                        "id", fid,
                        "name", String.valueOf(flow.getOrDefault("name", fid)),
                        "owner", String.valueOf(flow.getOrDefault("owner", "")),
                        "updatedAt", String.valueOf(flow.getOrDefault("updatedAt", ""))));
            }
        }

        List<String> matchedJobIds = new ArrayList<>();
        if (engineeringStore != null) {
            for (Map<String, Object> job : engineeringStore.listJobs(user)) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tasks = job.get("tasks") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
                boolean related = false;
                for (Map<String, Object> t : tasks) {
                    if (t.get("qualitySource") instanceof Map<?, ?> qs) {
                        Object fid = qs.get("flowId");
                        if (fid != null && matchedFlowIds.contains(String.valueOf(fid))) {
                            related = true;
                            break;
                        }
                    }
                    String sql = t.get("sql") == null ? "" : String.valueOf(t.get("sql"));
                    var refs = SqlTableReferenceExtractor.extract(sql,
                            t.get("catalog") == null ? safeCatalog : String.valueOf(t.get("catalog")),
                            t.get("schema") == null ? "" : String.valueOf(t.get("schema")));
                    if (refs.reads().stream().anyMatch(r -> SqlTableReferenceExtractor.matchesTable(r, safeCatalog, safeSchema, safeTable))
                            || refs.writes().stream().anyMatch(w -> SqlTableReferenceExtractor.matchesTable(w, safeCatalog, safeSchema, safeTable))) {
                        related = true;
                        break;
                    }
                }
                if (related) {
                    matchedJobIds.add(String.valueOf(job.get("id")));
                }
            }
        }

        List<Map<String, Object>> observations = store.listQualityObservationsForJobs(user.tenant(), matchedJobIds);
        long passed = observations.stream().filter(o -> "PASSED".equals(o.get("outcome"))).count();
        long violations = observations.stream().filter(o -> "VIOLATIONS".equals(o.get("outcome"))).count();
        long blocked = observations.stream().filter(o -> "BLOCKED".equals(o.get("outcome"))).count();
        double passRate = observations.isEmpty() ? 100.0 : Math.round((passed * 1000.0) / observations.size()) / 10.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cid);
        out.put("fqn", targetFqn);
        out.put("totalObservations", observations.size());
        out.put("passedCount", passed);
        out.put("violationsCount", violations);
        out.put("blockedCount", blocked);
        out.put("passRate", passRate);
        out.put("linkedFlows", linkedFlows);
        out.put("observations", observations);
        return out;
    }

    public Map<String, Object> columnProfile(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String engine,
            String catalog,
            String schema,
            String table,
            String column)
    {
        String safeCatalog = TrinoStatementBridge.validateSafeIdent(catalog, "catalog");
        String safeSchema = TrinoStatementBridge.validateSafeIdent(schema, "schema");
        String safeTable = TrinoStatementBridge.validateSafeIdent(table, "table");
        String safeCol = TrinoStatementBridge.validateSafeIdent(column, "column");
        String ssoToken = auth.requireUserSsoToken(user);
        String quotedFqn = TrinoStatementBridge.quoteTrinoIdent(safeCatalog) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeSchema) + "."
                + TrinoStatementBridge.quoteTrinoIdent(safeTable);
        String qCol = TrinoStatementBridge.quoteTrinoIdent(safeCol);

        String fullSql = "SELECT COUNT(*) AS total_rows, "
                + "COUNT(" + qCol + ") AS non_null_rows, "
                + "APPROX_DISTINCT(" + qCol + ") AS approx_distinct, "
                + "CAST(MIN(" + qCol + ") AS VARCHAR) AS min_val, "
                + "CAST(MAX(" + qCol + ") AS VARCHAR) AS max_val, "
                + "AVG(LENGTH(CAST(" + qCol + " AS VARCHAR))) AS avg_len, "
                + "MAX(LENGTH(CAST(" + qCol + " AS VARCHAR))) AS max_len "
                + "FROM " + quotedFqn;
        QueryProbe probe;
        try {
            probe = bridge.probeReadOnly(ssoToken, clientIp, user.identity().dedicatedEndpoint(), cid, safeCatalog, safeSchema, fullSql, 1);
        }
        catch (WorkspaceApiException ex) {
            if (ex.status() == 401 || ex.status() == 403) {
                throw ex;
            }
            // Fallback for non-orderable/complex types (ARRAY/MAP/ROW/JSON)
            String basicSql = "SELECT COUNT(*) AS total_rows, COUNT(" + qCol + ") AS non_null_rows FROM " + quotedFqn;
            probe = bridge.probeReadOnly(ssoToken, clientIp, user.identity().dedicatedEndpoint(), cid, safeCatalog, safeSchema, basicSql, 1);
        }

        List<Object> row = probe.rows().isEmpty() ? List.of() : probe.rows().getFirst();
        long totalRows = toLong(row, 0);
        long nonNullRows = toLong(row, 1);
        long nullRows = Math.max(0L, totalRows - nonNullRows);
        double nonNullPct = totalRows > 0 ? Math.round((nonNullRows * 1000.0) / totalRows) / 10.0 : 100.0;
        double nullPct = totalRows > 0 ? Math.round((nullRows * 1000.0) / totalRows) / 10.0 : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("column", safeCol);
        out.put("totalRows", totalRows);
        out.put("nonNullRows", nonNullRows);
        out.put("nullRows", nullRows);
        out.put("nonNullPct", nonNullPct);
        out.put("nullPct", nullPct);
        out.put("distinctCount", row.size() > 2 && row.get(2) instanceof Number n ? n.longValue() : null);
        out.put("minValue", row.size() > 3 && row.get(3) != null ? String.valueOf(row.get(3)) : null);
        out.put("maxValue", row.size() > 4 && row.get(4) != null ? String.valueOf(row.get(4)) : null);
        out.put("avgLength", row.size() > 5 && row.get(5) instanceof Number n ? Math.round(n.doubleValue() * 10.0) / 10.0 : null);
        out.put("maxLength", row.size() > 6 && row.get(6) instanceof Number n ? n.longValue() : null);
        out.put("profiledAt", Instant.now().toString());
        return out;
    }

    /* ==================== Parsing & Enterprise AuthZ Helpers ==================== */

    record ParsedDdl(String tableType, String format, String location, Map<String, String> properties) {}

    static ParsedDdl parseCreateTableDdl(String ddl)
    {
        if (ddl == null || ddl.isBlank()) {
            return new ParsedDdl("MANAGED", "", "", Map.of());
        }
        String upper = ddl.toUpperCase(Locale.ROOT);
        String type = "MANAGED";
        if (upper.contains("CREATE MATERIALIZED VIEW") || upper.contains("CREATE OR REPLACE MATERIALIZED VIEW")) {
            type = "MATERIALIZED_VIEW";
        }
        else if (upper.contains("CREATE VIEW") || upper.contains("CREATE OR REPLACE VIEW")) {
            type = "VIEW";
        }
        else if (upper.contains("EXTERNAL TABLE")) {
            type = "EXTERNAL";
        }

        Map<String, String> props = new LinkedHashMap<>();
        Matcher wb = WITH_BLOCK.matcher(ddl.trim());
        if (wb.find()) {
            String block = wb.group(1);
            Matcher pm = WITH_PAIR.matcher(block);
            while (pm.find()) {
                String k = pm.group(1).trim();
                String v = pm.group(2).trim();
                if (v.startsWith("'") && v.endsWith("'") && v.length() >= 2) {
                    v = v.substring(1, v.length() - 1).replace("''", "'");
                }
                props.put(k, v);
            }
        }
        String loc = props.getOrDefault("external_location", props.getOrDefault("location", ""));
        if (!loc.isBlank() && "MANAGED".equals(type)) {
            type = props.containsKey("external_location") ? "EXTERNAL" : "MANAGED";
        }
        String fmt = props.getOrDefault("format", "").toUpperCase(Locale.ROOT);
        return new ParsedDdl(type, fmt, loc, props);
    }

    static Map<String, Map<String, String>> groupProperties(Map<String, String> flat)
    {
        Map<String, Map<String, String>> groups = new LinkedHashMap<>();
        for (var e : flat.entrySet()) {
            String k = e.getKey();
            String group = "table";
            if (k.startsWith("write.") || k.startsWith("read.") || k.startsWith("history.") || k.startsWith("commit.") || k.startsWith("format-version")) {
                group = "iceberg";
            }
            else if (k.contains("location") || k.equals("format") || k.contains("compression") || k.contains("partitioning") || k.contains("sorted_by")) {
                group = "storage";
            }
            else if (k.contains(".")) {
                group = k.substring(0, k.indexOf('.'));
            }
            groups.computeIfAbsent(group, ignored -> new LinkedHashMap<>()).put(k, e.getValue());
        }
        return groups;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseSummaryValue(Object raw)
    {
        if (raw == null) {
            return Map.of();
        }
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        String text = String.valueOf(raw).trim();
        JsonNode parsed = WorkspaceJson.tryParse(text);
        if (parsed != null && parsed.isObject()) {
            return WorkspaceJson.MAPPER.convertValue(parsed, LinkedHashMap.class);
        }
        return text.isEmpty() ? Map.of() : Map.of("raw", text);
    }

    private void requireTableReadAccess(AuthenticatedUser user, String clientIp, String cid, String catalog, String schema, String table)
    {
        if (bridge == null || auth == null) {
            return;
        }
        String ssoToken = auth.requireUserSsoToken(user);
        Map<String, Object> effective = bridge.checkTableReadWrite(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                cid, catalog, schema, table);
        if (!Boolean.TRUE.equals(effective.get("canRead"))) {
            throw WorkspaceApiException.forbidden("TABLE_DENIED",
                    String.valueOf(effective.getOrDefault("readReason", "缺少目标数据表的读取权限")));
        }
    }

    private void requireGovernanceWriteAccess(
            AuthenticatedUser user,
            String clientIp,
            String cid,
            String objectKind,
            String objectFqn,
            boolean requiresAdminCert)
    {
        if (user.identity().canAdministerTenant()) {
            return;
        }
        if (requiresAdminCert || "CATALOG".equals(objectKind) || "SCHEMA".equals(objectKind)) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "仅租户管理员可设置资产认证状态或维护目录/Schema 级元数据");
        }
        if (bridge == null || auth == null || cid == null || cid.isBlank()) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "无权修改该目录资产元数据，需具备表写权限或租户管理员角色");
        }
        String[] parts = objectFqn == null ? new String[0] : objectFqn.trim().split("\\.");
        if (parts.length < 3) {
            throw WorkspaceApiException.forbidden("TENANT_ADMIN_REQUIRED", "非管理员维护表/列元数据须提供完整的 catalog.schema.table 路径");
        }
        String ssoToken = auth.requireUserSsoToken(user);
        Map<String, Object> effective = bridge.checkTableReadWrite(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                cid, parts[0], parts[1], parts[2]);
        if (!Boolean.TRUE.equals(effective.get("canWrite"))) {
            throw WorkspaceApiException.forbidden("TABLE_DENIED", "缺少目标数据表的写权限，仅表写权限持有者或租户管理员可修改元数据与外部血缘");
        }
    }

    private String resolvePermissionName(AuthenticatedUser user, String ssoToken, String clientIp, String cid, String catalog)
    {
        List<Map<String, Object>> catalogs = bridge.listCatalogs(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint());
        for (Map<String, Object> ds : catalogs) {
            if (cid.equals(String.valueOf(ds.get("cid"))) && catalog.equalsIgnoreCase(String.valueOf(ds.get("catalog")))) {
                Object perm = ds.get("permissionName");
                if (perm != null && !String.valueOf(perm).isBlank()) {
                    return String.valueOf(perm);
                }
            }
        }
        throw WorkspaceApiException.forbidden("CATALOG_NOT_GRANTED", "当前租户未授权访问该数据源目录或未配置企业权限标识");
    }

    private List<String> fetchAuthzUserRoles(String account)
            throws Exception
    {
        String encoded = URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest req = HttpRequest.newBuilder(URI.create(authzUrl + "/accounts/" + encoded + "/data-roles"))
                .timeout(AUTHZ_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 1024L * 1024));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        List<String> roles = new ArrayList<>();
        if (root != null && root.path("roles").isArray()) {
            for (JsonNode n : root.path("roles")) {
                if (n.isTextual() && !n.asText().isBlank()) {
                    roles.add(n.asText());
                }
            }
        }
        return roles;
    }

    private Map<String, List<String>> fetchAuthzTableGrants(String permissionName, String schema, String table)
            throws Exception
    {
        String body = WorkspaceJson.write(Map.of("tables", List.of(Map.of(
                "permissionName", permissionName,
                "schema", schema,
                "table", table))));
        HttpRequest req = HttpRequest.newBuilder(URI.create(authzUrl + "/table-grants"))
                .timeout(AUTHZ_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 1024L * 1024));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        List<String> read = new ArrayList<>();
        List<String> write = new ArrayList<>();
        if (root != null && root.path("grants").isArray()) {
            for (JsonNode g : root.path("grants")) {
                if (permissionName.equals(g.path("permissionName").asText())
                        && schema.equals(g.path("schema").asText())
                        && table.equals(g.path("table").asText())) {
                    g.path("read").forEach(n -> {
                        if (n.isTextual() && !n.asText().isBlank()) read.add(n.asText());
                    });
                    g.path("write").forEach(n -> {
                        if (n.isTextual() && !n.asText().isBlank()) write.add(n.asText());
                    });
                }
            }
        }
        return Map.of("read", read, "write", write);
    }

    private static void addLineageEntity(
            Map<String, Map<String, Object>> nodes,
            List<Map<String, Object>> items,
            Set<String> itemKeys,
            String nodeId,
            String name,
            String direction,
            String assetType,
            String owner,
            String lastActivity,
            String refId,
            String path,
            boolean removable)
    {
        nodes.putIfAbsent(nodeId, Map.of(
                "id", nodeId,
                "label", name,
                "fqn", path == null ? "" : path,
                "assetType", assetType,
                "direction", direction));
        String key = direction + "|" + nodeId;
        if (itemKeys.add(key)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", refId);
            item.put("nodeId", nodeId);
            item.put("name", name);
            item.put("direction", direction);
            item.put("assetType", assetType);
            item.put("owner", owner == null ? "" : owner);
            item.put("lastActivity", lastActivity == null ? "" : lastActivity);
            item.put("path", path == null ? "" : path);
            item.put("removable", removable);
            items.add(item);
        }
    }

    private static void addEdge(List<Map<String, Object>> edges, Set<String> edgeKeys, String from, String to, String label)
    {
        String key = from + "->" + to;
        if (edgeKeys.add(key)) {
            edges.add(Map.of("from", from, "to", to, "label", label));
        }
    }

    private static String shortName(String fqn)
    {
        int dot = fqn.lastIndexOf('.');
        return dot >= 0 && dot + 1 < fqn.length() ? fqn.substring(dot + 1) : fqn;
    }

    private static String joinFqn(Object cat, Object sch, Object tbl)
    {
        String c = cat == null ? "" : String.valueOf(cat).trim();
        String s = sch == null ? "" : String.valueOf(sch).trim();
        String t = tbl == null ? "" : String.valueOf(tbl).trim();
        if (t.isEmpty()) return "";
        if (!c.isEmpty() && !s.isEmpty()) return (c + "." + s + "." + t).toLowerCase(Locale.ROOT);
        if (!s.isEmpty()) return (s + "." + t).toLowerCase(Locale.ROOT);
        return t.toLowerCase(Locale.ROOT);
    }

    private static String nonBlank(Object primary, Object fallback)
    {
        String p = primary == null ? "" : String.valueOf(primary).trim();
        if (!p.isEmpty()) return p;
        return fallback == null ? "" : String.valueOf(fallback).trim();
    }

    private static long toLong(List<Object> row, int idx)
    {
        if (row.size() <= idx || row.get(idx) == null) {
            return 0L;
        }
        Object v = row.get(idx);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        }
        catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
