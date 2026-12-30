package io.uqp.workspace.domain.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.support.StoreSupport;
import org.jdbi.v3.core.Jdbi;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant-isolated PostgreSQL repository for Catalog Explorer governance metadata, external lineage,
 * and cross-asset read aggregations (approvals, audit history, query executions, quality observations, and SQL assets).
 */
public final class CatalogGovernanceStore
{
    private static final Set<String> VALID_KINDS = Set.of("CATALOG", "SCHEMA", "TABLE", "COLUMN");
    private static final Set<String> VALID_CERTS = Set.of("NONE", "CERTIFIED", "DEPRECATED");
    private static final Set<String> VALID_DIRECTIONS = Set.of("UPSTREAM", "DOWNSTREAM");

    private final Jdbi jdbi;

    public CatalogGovernanceStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
    }

    public List<Map<String, Object>> listAnnotations(String tenant, String cid, String prefix)
    {
        String safeCid = cid == null ? "" : cid.trim();
        String safePrefix = prefix == null ? "" : prefix.trim();
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT cid, object_kind, object_fqn, comment, tags_json, certification, updated_by, updated_at
                        FROM ws_catalog_annotation
                        WHERE tenant = :t
                          AND (:cid = '' OR cid = :cid)
                          AND (:prefix = '' OR object_fqn = :prefix OR object_fqn LIKE :prefixLike)
                        ORDER BY object_kind, object_fqn
                        """)
                .bind("t", tenant)
                .bind("cid", safeCid)
                .bind("prefix", safePrefix)
                .bind("prefixLike", safePrefix + ".%")
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("cid", rs.getString("cid"));
                    m.put("objectKind", rs.getString("object_kind"));
                    m.put("objectFqn", rs.getString("object_fqn"));
                    m.put("comment", rs.getString("comment"));
                    m.put("tags", parseMap(rs.getString("tags_json")));
                    m.put("certification", rs.getString("certification"));
                    m.put("updatedBy", rs.getString("updated_by"));
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    return m;
                }).list());
    }

    public Map<String, Object> upsertAnnotation(
            String tenant,
            String account,
            String cid,
            String objectKind,
            String objectFqn,
            String comment,
            Map<String, String> tags,
            String certification)
    {
        String normKind = objectKind == null ? "" : objectKind.trim().toUpperCase(Locale.ROOT);
        if (!VALID_KINDS.contains(normKind)) {
            throw WorkspaceApiException.badRequest("INVALID_OBJECT_KIND", "objectKind 必须为 CATALOG / SCHEMA / TABLE / COLUMN");
        }
        String cleanFqn = objectFqn == null ? "" : objectFqn.trim();
        if (cleanFqn.isEmpty() || cleanFqn.length() > 500) {
            throw WorkspaceApiException.badRequest("INVALID_OBJECT_FQN", "对象路径不能为空且不超过 500 字符");
        }
        String normCert = (certification == null || certification.isBlank()) ? "NONE" : certification.trim().toUpperCase(Locale.ROOT);
        if (!VALID_CERTS.contains(normCert)) {
            throw WorkspaceApiException.badRequest("INVALID_CERTIFICATION", "certification 必须为 NONE / CERTIFIED / DEPRECATED");
        }
        Map<String, String> cleanTags = new LinkedHashMap<>();
        if (tags != null) {
            for (var e : tags.entrySet()) {
                if (cleanTags.size() >= 30) {
                    break;
                }
                String k = e.getKey() == null ? "" : e.getKey().trim();
                String v = e.getValue() == null ? "" : e.getValue().trim();
                if (!k.isEmpty() && k.length() <= 64 && v.length() <= 128) {
                    cleanTags.put(k, v);
                }
            }
        }
        String cleanCid = cid == null ? "" : cid.trim();
        String trimmedComment = comment == null ? "" : comment.trim();
        String cleanComment = trimmedComment.length() > 4000 ? trimmedComment.substring(0, 4000) : trimmedComment;
        String tagsJson = WorkspaceJson.write(cleanTags);
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_catalog_annotation (tenant, cid, object_kind, object_fqn, comment, tags_json, certification, updated_by, updated_at)
                        VALUES (:t, :cid, :kind, :fqn, :comment, :tags, :cert, :u, NOW())
                        ON CONFLICT (tenant, cid, object_kind, object_fqn)
                        DO UPDATE SET comment = EXCLUDED.comment,
                                      tags_json = EXCLUDED.tags_json,
                                      certification = EXCLUDED.certification,
                                      updated_by = EXCLUDED.updated_by,
                                      updated_at = NOW()
                        """)
                .bind("t", tenant)
                .bind("cid", cleanCid)
                .bind("kind", normKind)
                .bind("fqn", cleanFqn)
                .bind("comment", cleanComment)
                .bind("tags", tagsJson)
                .bind("cert", normCert)
                .bind("u", account)
                .execute());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cid", cleanCid);
        out.put("objectKind", normKind);
        out.put("objectFqn", cleanFqn);
        out.put("comment", cleanComment);
        out.put("tags", cleanTags);
        out.put("certification", normCert);
        out.put("updatedBy", account);
        out.put("updatedAt", Instant.now().toString());
        return out;
    }

    public List<Map<String, Object>> listExternalLineage(String tenant, String cid, String tableFqn)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, cid, table_fqn, direction, name, system_type, entity_type, url, description, created_by, created_at
                        FROM ws_catalog_external_lineage
                        WHERE tenant = :t AND cid = :cid AND LOWER(table_fqn) = LOWER(:fqn)
                        ORDER BY created_at DESC
                        """)
                .bind("t", tenant)
                .bind("cid", cid == null ? "" : cid.trim())
                .bind("fqn", tableFqn == null ? "" : tableFqn.trim())
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("cid", rs.getString("cid"));
                    m.put("tableFqn", rs.getString("table_fqn"));
                    m.put("direction", rs.getString("direction"));
                    m.put("name", rs.getString("name"));
                    m.put("systemType", rs.getString("system_type"));
                    m.put("entityType", rs.getString("entity_type"));
                    m.put("url", rs.getString("url"));
                    m.put("description", rs.getString("description"));
                    m.put("createdBy", rs.getString("created_by"));
                    m.put("createdAt", tsStr(rs, "created_at"));
                    return m;
                }).list());
    }

    public Map<String, Object> addExternalLineage(
            String tenant,
            String account,
            String cid,
            String tableFqn,
            String direction,
            String name,
            String systemType,
            String entityType,
            String url,
            String description)
    {
        String dir = direction == null ? "" : direction.trim().toUpperCase(Locale.ROOT);
        if (!VALID_DIRECTIONS.contains(dir)) {
            throw WorkspaceApiException.badRequest("INVALID_DIRECTION", "direction 必须为 UPSTREAM 或 DOWNSTREAM");
        }
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 200) {
            throw WorkspaceApiException.badRequest("INVALID_NAME", "外部血缘名称不能为空");
        }
        String cleanUrl = url == null ? "" : url.trim();
        if (!cleanUrl.isEmpty() && !cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
            throw WorkspaceApiException.badRequest("INVALID_URL", "外部链接仅支持 http:// 或 https://");
        }
        String id = "lin-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String cleanSys = (systemType == null || systemType.isBlank()) ? "EXTERNAL" : systemType.trim();
        String cleanEnt = (entityType == null || entityType.isBlank()) ? "DATASET" : entityType.trim();
        String cleanDesc = description == null ? "" : description.trim();
        String cleanCid = cid == null ? "" : cid.trim();
        String cleanFqn = tableFqn == null ? "" : tableFqn.trim();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_catalog_external_lineage
                            (id, tenant, cid, table_fqn, direction, name, system_type, entity_type, url, description, created_by, created_at)
                        VALUES (:id, :t, :cid, :fqn, :dir, :name, :sys, :ent, :url, :desc, :u, NOW())
                        """)
                .bind("id", id)
                .bind("t", tenant)
                .bind("cid", cleanCid)
                .bind("fqn", cleanFqn)
                .bind("dir", dir)
                .bind("name", cleanName)
                .bind("sys", cleanSys)
                .bind("ent", cleanEnt)
                .bind("url", cleanUrl)
                .bind("desc", cleanDesc)
                .bind("u", account)
                .execute());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("cid", cleanCid);
        out.put("tableFqn", cleanFqn);
        out.put("direction", dir);
        out.put("name", cleanName);
        out.put("systemType", cleanSys);
        out.put("entityType", cleanEnt);
        out.put("url", cleanUrl);
        out.put("description", cleanDesc);
        out.put("createdBy", account);
        out.put("createdAt", Instant.now().toString());
        return out;
    }

    public boolean deleteExternalLineage(String tenant, String account, boolean admin, String id)
    {
        return jdbi.withHandle(h -> h.createUpdate("""
                        DELETE FROM ws_catalog_external_lineage
                        WHERE id = :id AND tenant = :t AND (:admin OR created_by = :u)
                        """)
                .bind("id", id)
                .bind("t", tenant)
                .bind("admin", admin)
                .bind("u", account)
                .execute() > 0);
    }

    public List<Map<String, Object>> listTableApprovals(String tenant, String catalog, String schema, String table)
    {
        String needleFull = "%" + schema + "." + table + "%";
        String needleTable = "%" + table + "%";
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, kind, title, status, risk_level, requester_account, approver_account,
                               target_summary, payload_json, created_at, decided_at, executed_at
                        FROM ws_approval
                        WHERE tenant = :t
                          AND kind IN ('TABLE_DDL', 'DATA_INGESTION', 'ETL_RELEASE')
                          AND (LOWER(target_summary) LIKE LOWER(:nf) OR LOWER(payload_json) LIKE LOWER(:nf)
                               OR (LOWER(target_summary) LIKE LOWER(:nt) AND LOWER(payload_json) LIKE LOWER(:cat)))
                        ORDER BY created_at DESC
                        LIMIT 100
                        """)
                .bind("t", tenant)
                .bind("nf", needleFull)
                .bind("nt", needleTable)
                .bind("cat", "%" + (catalog == null ? "" : catalog) + "%")
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("kind", rs.getString("kind"));
                    m.put("title", rs.getString("title"));
                    m.put("status", rs.getString("status"));
                    m.put("riskLevel", rs.getString("risk_level"));
                    m.put("requester", rs.getString("requester_account"));
                    m.put("approver", rs.getString("approver_account"));
                    m.put("targetSummary", rs.getString("target_summary"));
                    m.put("payload", parseMap(rs.getString("payload_json")));
                    m.put("createdAt", tsStr(rs, "created_at"));
                    m.put("decidedAt", tsStr(rs, "decided_at"));
                    m.put("executedAt", tsStr(rs, "executed_at"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listRecentExecutionsForTable(String tenant, String schema, String table, int days)
    {
        String needle = "%" + table + "%";
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, account, query_id, query_name, cid, catalog_name, schema_name,
                               sql_text, status, row_count, duration_ms, started_at
                        FROM ws_query_execution
                        WHERE tenant = :t
                          AND started_at >= NOW() - (:days || ' days')::interval
                          AND LOWER(sql_text) LIKE LOWER(:needle)
                        ORDER BY started_at DESC
                        LIMIT 500
                        """)
                .bind("t", tenant)
                .bind("days", Math.max(1, Math.min(days, 90)))
                .bind("needle", needle)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("account", rs.getString("account"));
                    m.put("queryId", rs.getString("query_id"));
                    m.put("queryName", rs.getString("query_name"));
                    m.put("cid", rs.getString("cid"));
                    m.put("catalog", rs.getString("catalog_name"));
                    m.put("schema", rs.getString("schema_name"));
                    m.put("sql", rs.getString("sql_text"));
                    m.put("status", rs.getString("status"));
                    m.put("rowCount", rs.getLong("row_count"));
                    m.put("durationMs", rs.getLong("duration_ms"));
                    m.put("startedAt", tsStr(rs, "started_at"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listTenantSavedQueries(String tenant, String account, boolean admin)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT q.id, q.name, q.owner, q.cid, q.catalog_name, q.schema_name, q.sql_text, q.run_count, q.updated_at
                        FROM ws_query q
                        WHERE q.tenant = :t
                          AND (:admin OR q.owner = :u OR EXISTS (
                              SELECT 1 FROM ws_acl a
                              WHERE a.tenant = q.tenant AND LOWER(a.resource_kind) = 'query' AND a.resource_id = q.id
                                AND (a.grantee_id = :u OR a.grantee_kind = 'TENANT')
                          ))
                        ORDER BY q.updated_at DESC
                        LIMIT 300
                        """)
                .bind("t", tenant)
                .bind("admin", admin)
                .bind("u", account)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("owner", rs.getString("owner"));
                    m.put("cid", rs.getString("cid"));
                    m.put("catalog", rs.getString("catalog_name"));
                    m.put("schema", rs.getString("schema_name"));
                    m.put("sql", rs.getString("sql_text"));
                    m.put("runCount", rs.getInt("run_count"));
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listTenantNotebooksWithCells(String tenant, String account, boolean admin)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT n.id, n.name, n.owner, n.default_catalog, n.default_schema, n.updated_at,
                               c.content AS cell_sql, c.catalog AS cell_catalog, c.schema_name AS cell_schema
                        FROM ws_notebook n
                        LEFT JOIN ws_notebook_cell c ON c.notebook_id = n.id AND c.cell_type = 'SQL'
                        WHERE n.tenant = :t
                          AND (:admin OR n.owner = :u OR EXISTS (
                              SELECT 1 FROM ws_acl a
                              WHERE a.tenant = n.tenant AND LOWER(a.resource_kind) = 'notebook' AND a.resource_id = n.id
                                AND (a.grantee_id = :u OR a.grantee_kind = 'TENANT')
                          ))
                        ORDER BY n.updated_at DESC
                        LIMIT 400
                        """)
                .bind("t", tenant)
                .bind("admin", admin)
                .bind("u", account)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("owner", rs.getString("owner"));
                    m.put("defaultCatalog", rs.getString("default_catalog"));
                    m.put("defaultSchema", rs.getString("default_schema"));
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    m.put("cellSql", rs.getString("cell_sql"));
                    m.put("cellCatalog", rs.getString("cell_catalog"));
                    m.put("cellSchema", rs.getString("cell_schema"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listTenantDashboardsWithWidgets(String tenant, String account, boolean admin)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT d.id, d.name, d.owner, d.updated_at,
                               w.sql_text, w.catalog, w.schema_name, w.query_id
                        FROM ws_dashboard d
                        LEFT JOIN ws_dashboard_widget w ON w.dashboard_id = d.id
                        WHERE d.tenant = :t
                          AND (:admin OR d.owner = :u OR d.published = TRUE OR EXISTS (
                              SELECT 1 FROM ws_acl a
                              WHERE a.tenant = d.tenant AND LOWER(a.resource_kind) = 'dashboard' AND a.resource_id = d.id
                                AND (a.grantee_id = :u OR a.grantee_kind = 'TENANT')
                          ))
                        ORDER BY d.updated_at DESC
                        LIMIT 400
                        """)
                .bind("t", tenant)
                .bind("admin", admin)
                .bind("u", account)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("owner", rs.getString("owner"));
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    m.put("sql", rs.getString("sql_text"));
                    m.put("catalog", rs.getString("catalog"));
                    m.put("schema", rs.getString("schema_name"));
                    m.put("queryId", rs.getString("query_id"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listTenantPrepFlows(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, name, owner, source_cid, source_catalog, source_schema, source_table,
                               steps_json, compiled_sql, updated_at
                        FROM ws_prep_flow
                        WHERE tenant = :t
                        ORDER BY updated_at DESC
                        LIMIT 200
                        """)
                .bind("t", tenant)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("owner", rs.getString("owner"));
                    m.put("sourceCid", rs.getString("source_cid"));
                    m.put("sourceCatalog", rs.getString("source_catalog"));
                    m.put("sourceSchema", rs.getString("source_schema"));
                    m.put("sourceTable", rs.getString("source_table"));
                    m.put("steps", parseList(rs.getString("steps_json")));
                    m.put("compiledSql", rs.getString("compiled_sql"));
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listTenantIngestionPipelines(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, name, owner, connector_type, source_config_json,
                               target_cid, target_catalog, target_schema, target_table, status, updated_at
                        FROM ws_ingestion_pipeline
                        WHERE tenant = :t
                        ORDER BY updated_at DESC
                        LIMIT 200
                        """)
                .bind("t", tenant)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("owner", rs.getString("owner"));
                    m.put("connectorType", rs.getString("connector_type"));
                    m.put("sourceConfig", parseMap(rs.getString("source_config_json")));
                    m.put("targetCid", rs.getString("target_cid"));
                    m.put("targetCatalog", rs.getString("target_catalog"));
                    m.put("targetSchema", rs.getString("target_schema"));
                    m.put("targetTable", rs.getString("target_table"));
                    String st = rs.getString("status");
                    m.put("status", st);
                    m.put("lastRunStatus", st);
                    m.put("updatedAt", tsStr(rs, "updated_at"));
                    return m;
                }).list());
    }

    public List<Map<String, Object>> listQualityObservationsForJobs(String tenant, List<String> jobIds)
    {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT o.run_id, r.job_id, r.job_name, o.task_key, o.rule_key, o.policy,
                               o.outcome, o.input_count, o.invalid_count, o.recorded_at
                        FROM ws_quality_observation o
                        JOIN ws_job_run r ON r.id = o.run_id
                        WHERE r.tenant = :t AND r.job_id IN (<jobIds>)
                        ORDER BY o.recorded_at DESC
                        LIMIT 100
                        """)
                .bind("t", tenant)
                .bindList("jobIds", jobIds)
                .map((rs, ctx) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("runId", rs.getString("run_id"));
                    m.put("jobId", rs.getString("job_id"));
                    m.put("jobName", rs.getString("job_name"));
                    m.put("taskKey", rs.getString("task_key"));
                    m.put("ruleKey", rs.getString("rule_key"));
                    m.put("policy", rs.getString("policy"));
                    m.put("outcome", rs.getString("outcome"));
                    Object in = rs.getObject("input_count");
                    Object inv = rs.getObject("invalid_count");
                    m.put("inputCount", in == null ? null : ((Number) in).longValue());
                    m.put("invalidCount", inv == null ? null : ((Number) inv).longValue());
                    m.put("recordedAt", tsStr(rs, "recorded_at"));
                    return m;
                }).list());
    }

    private static String tsStr(ResultSet rs, String column)
            throws SQLException
    {
        Instant inst = StoreSupport.toInstant(rs.getObject(column));
        return inst == null ? null : inst.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String raw)
    {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        JsonNode n = WorkspaceJson.tryParse(raw);
        if (n == null || !n.isObject()) {
            return Map.of();
        }
        return WorkspaceJson.MAPPER.convertValue(n, LinkedHashMap.class);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> parseList(String raw)
    {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        JsonNode n = WorkspaceJson.tryParse(raw);
        if (n == null || !n.isArray()) {
            return List.of();
        }
        return WorkspaceJson.MAPPER.convertValue(n, List.class);
    }
}
