package io.uqp.workspace.store;

import com.fasterxml.jackson.core.type.TypeReference;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.RouteSupport;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant-isolated PostgreSQL repository for all {@code ws_*} workspace tables.
 * Every read, update, and delete explicitly filters by {@code tenant = :tenant} and enforces owner/ACL checks.
 */
public final class WorkspaceStore
{
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final Jdbi jdbi;

    public WorkspaceStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
    }

    /* ==================== Audit ==================== */

    public void audit(String tenant, String account, String action, String resourceKind, String resourceId, String clientIp, Map<String, Object> detail)
    {
        audit(tenant, account, action, resourceKind, resourceId, clientIp, detail, null, null, null);
    }

    public void audit(
            String tenant,
            String account,
            String action,
            String resourceKind,
            String resourceId,
            String clientIp,
            Map<String, Object> detail,
            String principalId,
            String oauthSub,
            String approvalId)
    {
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_audit_log
                          (tenant, account, action, resource_kind, resource_id, client_ip, detail_json, principal_id, oauth_sub, approval_id, created_at)
                        VALUES
                          (:tenant, :account, :action, :kind, :rid, :ip, :detail, :pid, :sub, :apr, :now)
                        """)
                .bind("tenant", tenant)
                .bind("account", account)
                .bind("action", action)
                .bind("kind", resourceKind == null ? "" : resourceKind)
                .bind("rid", resourceId == null ? "" : resourceId)
                .bind("ip", clientIp == null ? "" : clientIp)
                .bind("detail", detail == null ? null : WorkspaceJson.write(detail))
                .bind("pid", principalId)
                .bind("sub", oauthSub)
                .bind("apr", approvalId)
                .bind("now", Timestamp.from(Instant.now()))
                .execute());
    }

    public List<Map<String, Object>> listAudit(String tenant, String account, boolean tenantAdminOrPlatform, int limit)
    {
        int cap = Math.max(1, Math.min(limit, 500));
        return jdbi.withHandle(h -> {
            String sql = tenantAdminOrPlatform
                    ? "SELECT id, tenant, account, action, resource_kind, resource_id, client_ip, detail_json, principal_id, oauth_sub, approval_id, created_at FROM ws_audit_log WHERE tenant = :tenant ORDER BY id DESC LIMIT :limit"
                    : "SELECT id, tenant, account, action, resource_kind, resource_id, client_ip, detail_json, principal_id, oauth_sub, approval_id, created_at FROM ws_audit_log WHERE tenant = :tenant AND account = :account ORDER BY id DESC LIMIT :limit";
            var q = h.createQuery(sql).bind("tenant", tenant).bind("limit", cap);
            if (!tenantAdminOrPlatform) {
                q.bind("account", account);
            }
            return q.mapToMap().list().stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("tenant", r.get("tenant"));
                m.put("account", r.get("account"));
                m.put("principalId", r.get("principal_id"));
                m.put("oauthSub", r.get("oauth_sub"));
                m.put("approvalId", r.get("approval_id"));
                m.put("action", r.get("action"));
                m.put("resourceKind", r.get("resource_kind"));
                m.put("resourceId", r.get("resource_id"));
                m.put("clientIp", r.get("client_ip"));
                var detail = WorkspaceJson.tryParse(str(r.get("detail_json")));
                // Older events contain SQL previews, result counts and raw alert values.
                if (detail instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                    object.remove(List.of("sqlPrefix", "observedValue", "rowCount", "exportedRows", "sampleRows"));
                    if ("ALERT_EVALUATE".equals(r.get("action"))) {
                        object.removeAll();
                        object.put("state", "CHECKED");
                    }
                }
                m.put("detail", detail);
                m.put("createdAt", toInstant(r.get("created_at")));
                return m;
            }).toList();
        });
    }

    /* ==================== Folders ==================== */

    public List<Map<String, Object>> listFolders(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, tenant, parent_id, name, owner, created_at, updated_at
                        FROM ws_folder WHERE tenant = :tenant ORDER BY name ASC
                        """)
                .bind("tenant", tenant)
                .mapToMap()
                .list()
                .stream()
                .map(WorkspaceStore::folderRow)
                .toList());
    }

    public Map<String, Object> createFolder(String tenant, String account, String parentId, String name)
    {
        if (name == null || name.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_NAME", "文件夹名称不能为空");
        }
        String cleanName = name.trim();
        String id = "fld-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            if (parentId != null && !parentId.isBlank()) {
                int exists = h.createQuery("SELECT COUNT(*) FROM ws_folder WHERE id = :pid AND tenant = :tenant")
                        .bind("pid", parentId)
                        .bind("tenant", tenant)
                        .mapTo(Integer.class)
                        .one();
                if (exists == 0) {
                    throw WorkspaceApiException.notFound("目标父目录不存在或不属于当前租户");
                }
            }
            h.createUpdate("""
                            INSERT INTO ws_folder (id, tenant, parent_id, name, owner, created_at, updated_at)
                            VALUES (:id, :tenant, :pid, :name, :owner, :now, :now)
                            """)
                    .bind("id", id)
                    .bind("tenant", tenant)
                    .bind("pid", (parentId == null || parentId.isBlank()) ? null : parentId)
                    .bind("name", cleanName)
                    .bind("owner", account)
                    .bind("now", Timestamp.from(now))
                    .execute();
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("tenantId", tenant);
        out.put("parentId", (parentId == null || parentId.isBlank()) ? null : parentId);
        out.put("name", cleanName);
        out.put("type", "folder");
        out.put("owner", account);
        out.put("createdAt", now);
        out.put("updatedAt", now);
        return out;
    }

    public void updateFolder(String tenant, String account, boolean admin, String id, String name, String parentId, boolean updateParent)
    {
        jdbi.useHandle(h -> {
            Map<String, Object> existing = h.createQuery("SELECT id, owner FROM ws_folder WHERE id = :id AND tenant = :tenant")
                    .bind("id", id)
                    .bind("tenant", tenant)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("文件夹不存在或不属于当前租户"));
            if (!admin && !account.equals(existing.get("owner"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅创建者或租户管理员可修改该文件夹");
            }
            if (name != null && !name.isBlank()) {
                h.createUpdate("UPDATE ws_folder SET name = :name, updated_at = :now WHERE id = :id AND tenant = :tenant")
                        .bind("name", name.trim())
                        .bind("now", Timestamp.from(Instant.now()))
                        .bind("id", id)
                        .bind("tenant", tenant)
                        .execute();
            }
            if (updateParent) {
                if (id.equals(parentId)) {
                    throw WorkspaceApiException.badRequest("INVALID_PARENT", "不能将文件夹移动到自身下");
                }
                if (parentId != null && !parentId.isBlank()) {
                    int exists = h.createQuery("SELECT COUNT(*) FROM ws_folder WHERE id = :pid AND tenant = :tenant")
                            .bind("pid", parentId)
                            .bind("tenant", tenant)
                            .mapTo(Integer.class)
                            .one();
                    if (exists == 0) {
                        throw WorkspaceApiException.notFound("目标父目录不存在或不属于当前租户");
                    }
                }
                h.createUpdate("UPDATE ws_folder SET parent_id = :pid, updated_at = :now WHERE id = :id AND tenant = :tenant")
                        .bind("pid", (parentId == null || parentId.isBlank()) ? null : parentId)
                        .bind("now", Timestamp.from(Instant.now()))
                        .bind("id", id)
                        .bind("tenant", tenant)
                        .execute();
            }
        });
    }

    public void deleteFolder(String tenant, String account, boolean admin, String id)
    {
        jdbi.useHandle(h -> {
            Map<String, Object> existing = h.createQuery("SELECT id, owner FROM ws_folder WHERE id = :id AND tenant = :tenant")
                    .bind("id", id)
                    .bind("tenant", tenant)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("文件夹不存在或不属于当前租户"));
            if (!admin && !account.equals(existing.get("owner"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅创建者或租户管理员可删除该文件夹");
            }
            h.createUpdate("UPDATE ws_query SET folder_id = NULL WHERE folder_id = :id AND tenant = :tenant")
                    .bind("id", id).bind("tenant", tenant).execute();
            h.createUpdate("UPDATE ws_folder SET parent_id = NULL WHERE parent_id = :id AND tenant = :tenant")
                    .bind("id", id).bind("tenant", tenant).execute();
            h.createUpdate("DELETE FROM ws_folder WHERE id = :id AND tenant = :tenant")
                    .bind("id", id).bind("tenant", tenant).execute();
        });
    }

    /* ==================== Queries & Versions & Comments & ACL ==================== */

    private static org.jdbi.v3.core.statement.Query visibleQueries(org.jdbi.v3.core.Handle h, String fields,
            String tenant, String account, boolean admin)
    {
        return visibleQueries(h, fields, tenant, account, admin, Set.of());
    }

    private static org.jdbi.v3.core.statement.Query visibleQueries(Handle h, String fields,
            String tenant, String account, boolean admin, Set<String> ids)
    {
        // UNION deduplicates an owner who also has a direct or tenant-wide grant.
        String visible = admin ? "" : """
                JOIN (
                    SELECT id FROM ws_query WHERE tenant = :tenant AND owner = :acct
                    UNION
                    SELECT resource_id FROM ws_acl WHERE tenant = :tenant AND resource_kind = 'query'
                      AND ((grantee_kind = 'TENANT' AND grantee_id = :tenant)
                           OR (grantee_kind = 'USER' AND grantee_id = :acct))
                ) visible ON visible.id = q.id
                """;
        String scope = ids.isEmpty() ? " ORDER BY q.updated_at DESC, q.id" : " AND q.id IN (<ids>)";
        var query = h.createQuery("SELECT " + fields + " FROM ws_query q " + visible
                + " WHERE q.tenant = :tenant" + scope).bind("tenant", tenant);
        if (!ids.isEmpty()) query.bindList("ids", ids);
        if (!admin) {
            query.bind("acct", account);
        }
        return query;
    }

    /** Only current readable definitions, never historic SQL from ws_query_version. */
    public static Map<String, Map<String, Object>> currentQueriesForReview(Handle h, AuthenticatedUser user, Set<String> ids)
    {
        if (ids.isEmpty()) return Map.of();
        Map<String, Map<String, Object>> current = new LinkedHashMap<>();
        visibleQueries(h, "q.id, q.sql_text AS sql, q.cid, q.engine, q.catalog_name AS catalog, q.schema_name AS schema",
                user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), ids)
                .mapToMap().forEach(row -> current.put(str(row.get("id")), row));
        if (current.size() != ids.size()) {
            throw WorkspaceApiException.forbidden("JOB_FORBIDDEN", "无权查看作业引用的全部查询");
        }
        return current;
    }

    /** Name lookup must not fetch SQL, comments or the version history of every accessible query. */
    public List<Map<String, Object>> listQuerySummaries(String tenant, String account, boolean admin)
    {
        return jdbi.withHandle(h -> visibleQueries(h, """
                        q.id, q.name, q.owner, q.cid, q.catalog_name AS catalog, q.schema_name AS schema,
                               CASE WHEN q.cli_request_key IS NULL OR q.cli_request_key LIKE '@genie/%'
                                    THEN 'workspace' ELSE 'bd-cli' END AS source
                        """, tenant, account, admin)
                .mapToMap().list());
    }

    public List<Map<String, Object>> listQueries(String tenant, String account, boolean admin)
    {
        return jdbi.withHandle(h -> {
            Set<String> favIds = Set.copyOf(h.createQuery(
                            "SELECT target_id FROM ws_favorite WHERE tenant = :tenant AND account = :acct AND target_kind = 'query'")
                    .bind("tenant", tenant)
                    .bind("acct", account)
                    .mapTo(String.class)
                    .list());
            List<Map<String, Object>> rows = visibleQueries(h, "q.*", tenant, account, admin).mapToMap().list();
            var ids = rows.stream().map(r -> str(r.get("id"))).toList();
            var versions = loadVersions(h, tenant, ids);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> r : rows) {
                String qid = str(r.get("id"));
                out.add(queryRow(r, favIds.contains(qid), versions.getOrDefault(qid, List.of())));
            }
            return out;
        });
    }

    public Map<String, Object> getQuery(String tenant, String account, boolean admin, String queryId)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> row = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :tenant")
                    .bind("id", queryId)
                    .bind("tenant", tenant)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canReadQuery(h, tenant, account, admin, row)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "您没有查看该查询的权限");
            }
            boolean fav = h.createQuery("SELECT COUNT(*) FROM ws_favorite WHERE tenant = :t AND account = :a AND target_kind = 'query' AND target_id = :id")
                    .bind("t", tenant).bind("a", account).bind("id", queryId).mapTo(Integer.class).one() > 0;
            return queryRow(row, fav, loadVersions(h, tenant, List.of(queryId)).getOrDefault(queryId, List.of()));
        });
    }

    public record ScheduleSource(String name, Instant updatedAt) {}

    /** Pin the saved query until the job transaction commits, without loading SQL or revision history. */
    public static ScheduleSource lockScheduleSource(Handle h, String tenant, String account, boolean admin, String queryId)
    {
        Map<String, Object> row = h.createQuery("""
                        SELECT id, owner, name, updated_at
                        FROM ws_query WHERE tenant=:tenant AND id=:id FOR SHARE
                        """)
                .bind("tenant", tenant).bind("id", queryId).mapToMap().findOne()
                .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
        if (!canReadQuery(h, tenant, account, admin, row)) {
            throw WorkspaceApiException.forbidden("FORBIDDEN", "您没有查看该查询的权限");
        }
        return new ScheduleSource(str(row.get("name")), toInstant(row.get("updated_at")));
    }

    public Map<String, Object> createQuery(
            String tenant,
            String account,
            String name,
            String description,
            String sqlText,
            String folderId,
            String cid,
            String catalogName,
            String schemaName,
            String engine,
            List<String> tags)
    {
        QueryDraft draft = new QueryDraft(name, description, sqlText, cid, catalogName, schemaName, engine, tags);
        return createQuery(tenant, account, folderId, draft, null).query();
    }

    public record QueryDraft(String name, String description, String sql, String cid, String catalog,
            String schema, String engine, List<String> tags) {}

    /** Both channels use the existing (tenant, owner, key) uniqueness constraint. The CLI rejects @ and /. */
    public record CliRequest(String key, String hash, String clientIp)
    {
        private static final String GENIE_PREFIX = "@genie/";

        public static CliRequest genie(String requestKey, String hash, String clientIp)
        {
            return new CliRequest(GENIE_PREFIX + requestKey, hash, clientIp);
        }

        private static boolean fromGenie(Object key)
        {
            return key instanceof String value && value.startsWith(GENIE_PREFIX);
        }
    }

    public record QueryCreation(boolean created, Map<String, Object> query) {}

    public QueryCreation createQuery(String tenant, String account, String folderId, QueryDraft draft, CliRequest request)
    {
        String name = draft.name();
        if (name == null || name.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_NAME", "查询名称不能为空");
        }
        String id = "qry-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String verId = "ver-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant now = Instant.now();
        String safeSql = draft.sql() == null ? "" : draft.sql();
        String safeDesc = draft.description() == null ? "" : draft.description().trim();
        String safeEngine = (draft.engine() == null || draft.engine().isBlank()) ? "TRINO" : draft.engine().trim().toUpperCase(java.util.Locale.ROOT);
        String savedId = jdbi.inTransaction(h -> {
            if (folderId != null && !folderId.isBlank()) {
                int exists = h.createQuery("SELECT COUNT(*) FROM ws_folder WHERE id = :fid AND tenant = :t")
                        .bind("fid", folderId).bind("t", tenant).mapTo(Integer.class).one();
                if (exists == 0) {
                    throw WorkspaceApiException.notFound("目标目录不存在或不属于当前租户");
                }
            }
            int inserted = h.createUpdate("""
                            INSERT INTO ws_query
                              (id, tenant, folder_id, name, description, sql_text, cid, catalog_name, schema_name, engine, owner, tags_json, created_at, updated_at,
                               cli_request_key, cli_request_hash)
                            VALUES (:id, :tenant, :fid, :name, :desc, :sql, :cid, :cat, :sch, :eng, :owner, :tags, :now, :now,
                                    :requestKey, :requestHash)
                            ON CONFLICT (tenant, owner, cli_request_key) DO NOTHING
                            """)
                    .bind("requestKey", request == null ? null : request.key())
                    .bind("requestHash", request == null ? null : request.hash())
                    .bind("id", id)
                    .bind("tenant", tenant)
                    .bind("fid", (folderId == null || folderId.isBlank()) ? null : folderId)
                    .bind("name", name.trim())
                    .bind("desc", safeDesc)
                    .bind("sql", safeSql)
                    .bind("cid", draft.cid())
                    .bind("cat", draft.catalog() == null ? "" : draft.catalog().trim())
                    .bind("sch", draft.schema() == null ? "" : draft.schema().trim())
                    .bind("eng", safeEngine)
                    .bind("owner", account)
                    .bind("tags", WorkspaceJson.write(draft.tags() == null ? List.of() : draft.tags()))
                    .bind("now", Timestamp.from(now))
                    .execute();
            if (inserted == 0 && request != null) {
                return h.createQuery("""
                                SELECT id FROM ws_query WHERE tenant = :tenant AND owner = :owner
                                  AND cli_request_key = :key AND cli_request_hash = :hash
                                """)
                        .bind("tenant", tenant).bind("owner", account)
                        .bind("key", request.key()).bind("hash", request.hash())
                        .mapTo(String.class).findOne()
                        .orElseThrow(() -> new WorkspaceApiException(409, "REQUEST_ID_CONFLICT",
                                CliRequest.fromGenie(request.key()) ? "本次保存请求已用于其他内容，请重新核对回答"
                                        : "该请求编号已用于其他内容，请更换 --request-id"));
            }
            h.createUpdate("""
                            INSERT INTO ws_query_version (id, tenant, query_id, version_num, sql_text, author, comment, created_at)
                            VALUES (:vid, :tenant, :qid, 1, :sql, :author, '初始版本', :now)
                            """)
                    .bind("vid", verId)
                    .bind("tenant", tenant)
                    .bind("qid", id)
                    .bind("sql", safeSql)
                    .bind("author", account)
                    .bind("now", Timestamp.from(now))
                    .execute();
            if (request != null) {
                h.createUpdate("""
                                INSERT INTO ws_audit_log (tenant, account, action, resource_kind, resource_id, client_ip, detail_json, created_at)
                                VALUES (:tenant, :account, 'QUERY_CREATE', 'query', :id, :ip, :detail, :now)
                                """)
                        .bind("tenant", tenant).bind("account", account).bind("id", id)
                        .bind("ip", request.clientIp())
                        .bind("detail", WorkspaceJson.write(Map.of("source", CliRequest.fromGenie(request.key()) ? "genie" : "bd-cli")))
                        .bind("now", Timestamp.from(now)).execute();
            }
            return id;
        });
        return new QueryCreation(id.equals(savedId), getQuery(tenant, account, false, savedId));
    }

    public Map<String, Object> updateQuery(
            String tenant,
            String account,
            boolean admin,
            String queryId,
            String name,
            String description,
            String sqlText,
            String folderId,
            boolean updateFolder,
            String cid,
            String catalogName,
            String schemaName,
            String engine,
            List<String> tags,
            String versionComment)
    {
        jdbi.useTransaction(h -> {
            Map<String, Object> row = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :tenant")
                    .bind("id", queryId).bind("tenant", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canEditQuery(h, tenant, account, admin, row)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "您没有编辑该查询的权限");
            }
            String nextName = (name != null && !name.isBlank()) ? name.trim() : str(row.get("name"));
            String nextDesc = description != null ? description.trim() : str(row.get("description"));
            String prevSql = str(row.get("sql_text"));
            String nextSql = sqlText != null ? sqlText : prevSql;
            String nextFolder;
            if (updateFolder) {
                if (folderId == null || folderId.isBlank()) {
                    nextFolder = null;
                }
                else {
                    String candidate = folderId.trim();
                    int exists = h.createQuery("SELECT COUNT(*) FROM ws_folder WHERE id = :fid AND tenant = :tenant")
                            .bind("fid", candidate).bind("tenant", tenant).mapTo(Integer.class).one();
                    if (exists == 0) {
                        throw WorkspaceApiException.badRequest("FOLDER_NOT_FOUND", "目标目录不存在或不属于当前租户");
                    }
                    nextFolder = candidate;
                }
            }
            else {
                Object existingFolder = row.get("folder_id");
                nextFolder = (existingFolder == null || existingFolder.toString().isBlank()) ? null : existingFolder.toString();
            }
            String nextCid = cid != null ? cid : str(row.get("cid"));
            String nextCat = catalogName != null ? catalogName.trim() : str(row.get("catalog_name"));
            String nextSch = schemaName != null ? schemaName.trim() : str(row.get("schema_name"));
            String nextEng = engine != null && !engine.isBlank() ? engine.trim().toUpperCase(java.util.Locale.ROOT) : str(row.get("engine"));
            String nextTags = tags != null ? WorkspaceJson.write(tags) : str(row.get("tags_json"));
            Instant now = Instant.now();

            h.createUpdate("""
                            UPDATE ws_query
                            SET name = :name, description = :desc, sql_text = :sql, folder_id = :fid,
                                cid = :cid, catalog_name = :cat, schema_name = :sch, engine = :eng,
                                tags_json = :tags, updated_at = :now
                            WHERE id = :id AND tenant = :tenant
                            """)
                    .bind("name", nextName)
                    .bind("desc", nextDesc)
                    .bind("sql", nextSql)
                    .bind("fid", nextFolder)
                    .bind("cid", nextCid)
                    .bind("cat", nextCat)
                    .bind("sch", nextSch)
                    .bind("eng", nextEng)
                    .bind("tags", nextTags)
                    .bind("now", Timestamp.from(now))
                    .bind("id", queryId)
                    .bind("tenant", tenant)
                    .execute();

            if (sqlText != null && !sqlText.equals(prevSql)) {
                int maxVer = h.createQuery("SELECT COALESCE(MAX(version_num), 0) FROM ws_query_version WHERE query_id = :qid AND tenant = :tenant")
                        .bind("qid", queryId).bind("tenant", tenant).mapTo(Integer.class).one();
                h.createUpdate("""
                                INSERT INTO ws_query_version (id, tenant, query_id, version_num, sql_text, author, comment, created_at)
                                VALUES (:vid, :tenant, :qid, :ver, :sql, :author, :comment, :now)
                                """)
                        .bind("vid", "ver-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                        .bind("tenant", tenant)
                        .bind("qid", queryId)
                        .bind("ver", maxVer + 1)
                        .bind("sql", nextSql)
                        .bind("author", account)
                        .bind("comment", versionComment == null || versionComment.isBlank() ? "通过 SQL 编辑器保存" : versionComment.trim())
                        .bind("now", Timestamp.from(now))
                        .execute();
            }
        });
        return getQuery(tenant, account, admin, queryId);
    }

    public void deleteQuery(String tenant, String account, boolean admin, String queryId)
    {
        jdbi.useTransaction(h -> {
            Map<String, Object> row = h.createQuery("SELECT owner FROM ws_query WHERE id = :id AND tenant = :tenant")
                    .bind("id", queryId).bind("tenant", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!admin && !account.equals(row.get("owner"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅创建者或租户管理员可删除该查询");
            }
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'query' AND resource_id = :id")
                    .bind("t", tenant).bind("id", queryId).execute();
            h.createUpdate("DELETE FROM ws_favorite WHERE tenant = :t AND target_kind = 'query' AND target_id = :id")
                    .bind("t", tenant).bind("id", queryId).execute();
            h.createUpdate("DELETE FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).execute();
        });
    }

    public List<Map<String, Object>> listComments(String tenant, String account, boolean admin, String queryId)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> q = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canReadQuery(h, tenant, account, admin, q)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "无权查看该查询评论");
            }
            return h.createQuery("SELECT id, author, body, resolved, created_at FROM ws_query_comment WHERE tenant = :t AND query_id = :qid ORDER BY created_at ASC")
                    .bind("t", tenant).bind("qid", queryId).mapToMap().list().stream()
                    .map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", r.get("id"));
                        m.put("author", r.get("author"));
                        m.put("body", r.get("body"));
                        m.put("resolved", Boolean.TRUE.equals(r.get("resolved")));
                        m.put("createdAt", toInstant(r.get("created_at")));
                        return m;
                    }).toList();
        });
    }

    public Map<String, Object> addComment(String tenant, String account, boolean admin, String queryId, String body)
    {
        if (body == null || body.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_COMMENT", "评论内容不能为空");
        }
        String id = "cmt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            Map<String, Object> q = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canReadQuery(h, tenant, account, admin, q)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "无权评论该查询");
            }
            h.createUpdate("INSERT INTO ws_query_comment (id, tenant, query_id, author, body, resolved, created_at) VALUES (:id, :t, :qid, :author, :body, FALSE, :now)")
                    .bind("id", id).bind("t", tenant).bind("qid", queryId).bind("author", account).bind("body", body.trim()).bind("now", Timestamp.from(now)).execute();
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("author", account);
        out.put("body", body.trim());
        out.put("resolved", false);
        out.put("createdAt", now);
        return out;
    }

    public void toggleCommentResolved(String tenant, String account, boolean admin, String queryId, String commentId)
    {
        jdbi.useHandle(h -> {
            Map<String, Object> q = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canReadQuery(h, tenant, account, admin, q)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "无权操作该查询评论");
            }
            Map<String, Object> c = h.createQuery("SELECT author FROM ws_query_comment WHERE id = :cid AND query_id = :qid AND tenant = :t")
                    .bind("cid", commentId).bind("qid", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("评论不存在或不属于当前租户"));
            if (!admin && !account.equals(c.get("author")) && !account.equals(q.get("owner"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅评论作者、查询创建者或管理员可标记解决状态");
            }
            h.createUpdate("UPDATE ws_query_comment SET resolved = NOT resolved WHERE id = :cid AND query_id = :qid AND tenant = :t")
                    .bind("cid", commentId).bind("qid", queryId).bind("t", tenant).execute();
        });
    }

    public void deleteComment(String tenant, String account, boolean admin, String queryId, String commentId)
    {
        jdbi.useHandle(h -> {
            Map<String, Object> c = h.createQuery("SELECT author FROM ws_query_comment WHERE id = :cid AND query_id = :qid AND tenant = :t")
                    .bind("cid", commentId).bind("qid", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("评论不存在或不属于当前租户"));
            if (!admin && !account.equals(c.get("author"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅评论作者或管理员可删除");
            }
            h.createUpdate("DELETE FROM ws_query_comment WHERE id = :cid AND tenant = :t").bind("cid", commentId).bind("t", tenant).execute();
        });
    }

    /* ==================== Intra-Tenant ACL ==================== */

    public List<Map<String, Object>> listQueryAcl(String tenant, String account, boolean admin, String queryId)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> q = h.createQuery("SELECT * FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!canReadQuery(h, tenant, account, admin, q)) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "无权查看该查询共享设置");
            }
            return h.createQuery("SELECT id, grantee_kind, grantee_id, permission, granted_by, created_at FROM ws_acl WHERE tenant = :t AND resource_kind = 'query' AND resource_id = :qid ORDER BY created_at ASC")
                    .bind("t", tenant).bind("qid", queryId).mapToMap().list().stream()
                    .map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", r.get("id"));
                        m.put("granteeKind", r.get("grantee_kind"));
                        m.put("granteeId", r.get("grantee_id"));
                        m.put("permission", r.get("permission"));
                        m.put("grantedBy", r.get("granted_by"));
                        m.put("createdAt", toInstant(r.get("created_at")));
                        return m;
                    }).toList();
        });
    }

    public List<Map<String, Object>> replaceQueryAcl(String tenant, String account, boolean admin, String queryId, List<Map<String, String>> entries)
    {
        jdbi.useTransaction(h -> {
            Map<String, Object> q = h.createQuery("SELECT owner FROM ws_query WHERE id = :id AND tenant = :t")
                    .bind("id", queryId).bind("t", tenant).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("查询不存在或不属于当前租户"));
            if (!admin && !account.equals(q.get("owner"))) {
                throw WorkspaceApiException.forbidden("FORBIDDEN", "仅创建者或租户管理员可调整共享权限");
            }
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'query' AND resource_id = :qid")
                    .bind("t", tenant).bind("qid", queryId).execute();
            Instant now = Instant.now();
            if (entries != null) {
                for (Map<String, String> e : entries) {
                    String kind = e.getOrDefault("granteeKind", "USER").trim().toUpperCase(java.util.Locale.ROOT);
                    String granteeId = e.getOrDefault("granteeId", "").trim();
                    String perm = e.getOrDefault("permission", "VIEW").trim().toUpperCase(java.util.Locale.ROOT);
                    if (!Set.of("USER", "TENANT").contains(kind) || !Set.of("VIEW", "EDIT").contains(perm)) {
                        throw WorkspaceApiException.badRequest("INVALID_ACL", "共享对象或权限类型不合法");
                    }
                    if ("TENANT".equals(kind) && !tenant.equals(granteeId)) {
                        throw WorkspaceApiException.forbidden("CROSS_TENANT_SHARE_DENIED", "禁止跨租户共享查询，只能共享给当前租户内成员");
                    }
                    if (granteeId.isEmpty()) {
                        continue;
                    }
                    h.createUpdate("""
                                    INSERT INTO ws_acl (id, tenant, resource_kind, resource_id, grantee_kind, grantee_id, permission, granted_by, created_at)
                                    VALUES (:id, :t, 'query', :qid, :gk, :gid, :perm, :by, :now)
                                    ON CONFLICT (tenant, resource_kind, resource_id, grantee_kind, grantee_id) DO UPDATE SET permission = :perm
                                    """)
                            .bind("id", "acl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                            .bind("t", tenant).bind("qid", queryId).bind("gk", kind).bind("gid", granteeId)
                            .bind("perm", perm).bind("by", account).bind("now", Timestamp.from(now))
                            .execute();
                }
            }
        });
        return listQueryAcl(tenant, account, admin, queryId);
    }

    /* ==================== Favorites & Recents & History ==================== */

    public boolean toggleFavorite(String tenant, String account, String kind, String targetId)
    {
        return jdbi.withHandle(h -> {
            int deleted = h.createUpdate("DELETE FROM ws_favorite WHERE tenant = :t AND account = :a AND target_kind = :k AND target_id = :id")
                    .bind("t", tenant).bind("a", account).bind("k", kind).bind("id", targetId).execute();
            if (deleted > 0) {
                return false;
            }
            h.createUpdate("INSERT INTO ws_favorite (tenant, account, target_kind, target_id, created_at) VALUES (:t, :a, :k, :id, :now)")
                    .bind("t", tenant).bind("a", account).bind("k", kind).bind("id", targetId).bind("now", Timestamp.from(Instant.now())).execute();
            return true;
        });
    }

    public List<String> listFavoriteTables(String tenant, String account)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT target_id FROM ws_favorite WHERE tenant = :t AND account = :a AND target_kind = 'table' ORDER BY created_at DESC")
                .bind("t", tenant).bind("a", account).mapTo(String.class).list());
    }

    public List<Map<String, Object>> listRecents(String tenant, String account)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT id, tenant, target_kind, ref_id, name, path, opened_at FROM ws_recent WHERE tenant = :t AND account = :a ORDER BY opened_at DESC LIMIT 40")
                .bind("t", tenant).bind("a", account).mapToMap().list().stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", r.get("id"));
                    m.put("tenantId", r.get("tenant"));
                    m.put("kind", r.get("target_kind"));
                    m.put("refId", r.get("ref_id"));
                    m.put("name", r.get("name"));
                    m.put("path", r.get("path"));
                    m.put("openedAt", toInstant(r.get("opened_at")));
                    return m;
                }).toList());
    }

    public void recordRecent(String tenant, String account, String kind, String refId, String name, String path)
    {
        jdbi.useTransaction(h -> {
            h.createUpdate("DELETE FROM ws_recent WHERE tenant = :t AND account = :a AND target_kind = :k AND ref_id = :ref")
                    .bind("t", tenant).bind("a", account).bind("k", kind).bind("ref", refId).execute();
            h.createUpdate("INSERT INTO ws_recent (id, tenant, account, target_kind, ref_id, name, path, opened_at) VALUES (:id, :t, :a, :k, :ref, :name, :path, :now)")
                    .bind("id", "rec-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                    .bind("t", tenant).bind("a", account).bind("k", kind).bind("ref", refId)
                    .bind("name", name == null ? refId : name)
                    .bind("path", path == null ? "" : path)
                    .bind("now", Timestamp.from(Instant.now()))
                    .execute();
        });
    }

    public List<Map<String, Object>> listHistory(String tenant, String account, boolean admin, int limit)
    {
        int cap = Math.max(1, Math.min(limit, 500));
        return jdbi.withHandle(h -> {
            String sql = admin
                    ? "SELECT * FROM ws_query_execution WHERE tenant = :t ORDER BY started_at DESC LIMIT :limit"
                    : "SELECT * FROM ws_query_execution WHERE tenant = :t AND account = :a ORDER BY started_at DESC LIMIT :limit";
            var q = h.createQuery(sql).bind("t", tenant).bind("limit", cap);
            if (!admin) {
                q.bind("a", account);
            }
            return q.mapToMap().list().stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("tenantId", r.get("tenant"));
                m.put("queryId", r.get("query_id"));
                m.put("name", r.get("query_name"));
                boolean own = account.equals(r.get("account"));
                m.put("sql", own ? r.get("sql_text") : "");
                m.put("cid", r.get("cid"));
                m.put("engine", r.get("engine"));
                m.put("catalog", r.get("catalog_name"));
                m.put("schema", r.get("schema_name"));
                m.put("warehouseId", buildWarehouseId(r.get("cid"), r.get("catalog_name")));
                m.put("user", r.get("account"));
                m.put("readOnly", Boolean.TRUE.equals(r.get("read_only")));
                m.put("gatewayQueryId", r.get("gateway_query_id"));
                m.put("startedAt", toInstant(r.get("started_at")));
                m.put("durationMs", r.get("duration_ms") instanceof Number n ? n.longValue() : 0L);
                String st = str(r.get("status"));
                m.put("status", switch (st) {
                    case "SUCCEEDED" -> "success";
                    case "CANCELLED" -> "cancelled";
                    case "RUNNING" -> "running";
                    default -> "failed";
                });
                m.put("rowCount", own && r.get("row_count") instanceof Number n ? n.longValue() : 0L);
                m.put("errorCode", r.get("error_code"));
                m.put("errorMessage", own ? r.get("error_message") : null);
                m.put("source", "sql-editor");
                m.put("statementCount", 1);
                return m;
            }).toList();
        });
    }

    public void deleteHistory(String tenant, String account, boolean admin, String execId)
    {
        jdbi.useHandle(h -> {
            String sql = admin
                    ? "DELETE FROM ws_query_execution WHERE id = :id AND tenant = :t"
                    : "DELETE FROM ws_query_execution WHERE id = :id AND tenant = :t AND account = :a";
            var u = h.createUpdate(sql).bind("id", execId).bind("t", tenant);
            if (!admin) {
                u.bind("a", account);
            }
            if (u.execute() == 0) {
                throw WorkspaceApiException.notFound("执行记录不存在或无权删除");
            }
        });
    }

    /* ==================== Helpers ==================== */

    private static boolean canReadQuery(Handle h, String tenant, String account, boolean admin, Map<String, Object> row)
    {
        if (admin || account.equals(row.get("owner"))) {
            return true;
        }
        int cnt = h.createQuery("""
                        SELECT COUNT(*) FROM ws_acl
                        WHERE tenant = :t AND resource_kind = 'query' AND resource_id = :qid
                          AND ((grantee_kind = 'TENANT' AND grantee_id = :t)
                               OR (grantee_kind = 'USER' AND grantee_id = :a))
                        """)
                .bind("t", tenant).bind("qid", row.get("id")).bind("a", account).mapTo(Integer.class).one();
        return cnt > 0;
    }

    private boolean canEditQuery(org.jdbi.v3.core.Handle h, String tenant, String account, boolean admin, Map<String, Object> row)
    {
        if (admin || account.equals(row.get("owner"))) {
            return true;
        }
        int cnt = h.createQuery("""
                        SELECT COUNT(*) FROM ws_acl
                        WHERE tenant = :t AND resource_kind = 'query' AND resource_id = :qid AND permission = 'EDIT'
                          AND ((grantee_kind = 'TENANT' AND grantee_id = :t)
                               OR (grantee_kind = 'USER' AND grantee_id = :a))
                        """)
                .bind("t", tenant).bind("qid", row.get("id")).bind("a", account).mapTo(Integer.class).one();
        return cnt > 0;
    }

    private static Map<String, List<Map<String, Object>>> loadVersions(org.jdbi.v3.core.Handle h, String tenant, List<String> ids)
    {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        // Bound the number of parameters even for a tenant admin with thousands of visible assets.
        int batchSize = 500;
        for (int start = 0; start < ids.size(); start += batchSize) {
            h.createQuery("""
                            SELECT query_id, id, version_num, sql_text, author, comment, created_at FROM ws_query_version
                            WHERE tenant = :t AND query_id IN (<ids>) ORDER BY query_id, version_num
                            """)
                    .bind("t", tenant).bindList("ids", ids.subList(start, Math.min(start + batchSize, ids.size())))
                    .mapToMap().forEach(v -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", v.get("id"));
                        m.put("version", v.get("version_num"));
                        m.put("sql", v.get("sql_text"));
                        m.put("author", v.get("author"));
                        m.put("comment", v.get("comment"));
                        m.put("savedAt", toInstant(v.get("created_at")));
                        result.computeIfAbsent(str(v.get("query_id")), k -> new ArrayList<>()).add(m);
                    });
        }
        return result;
    }

    private static Map<String, Object> folderRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("parentId", r.get("parent_id"));
        m.put("name", r.get("name"));
        m.put("type", "folder");
        m.put("owner", r.get("owner"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> queryRow(Map<String, Object> r, boolean favorite, List<Map<String, Object>> versions)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        Object key = r.get("cli_request_key");
        m.put("source", key == null || CliRequest.fromGenie(key) ? "workspace" : "bd-cli");
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("folderId", r.get("folder_id"));
        m.put("name", r.get("name"));
        m.put("description", str(r.get("description")));
        m.put("sql", str(r.get("sql_text")));
        m.put("cid", r.get("cid"));
        m.put("catalog", str(r.get("catalog_name")));
        m.put("schema", str(r.get("schema_name")));
        m.put("engine", str(r.get("engine")));
        m.put("warehouseId", buildWarehouseId(r.get("cid"), r.get("catalog_name")));
        m.put("owner", r.get("owner"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        List<String> tags = List.of();
        try {
            String raw = str(r.get("tags_json"));
            if (!raw.isBlank()) {
                tags = WorkspaceJson.MAPPER.readValue(raw, STRING_LIST);
            }
        }
        catch (Exception ignored) {
        }
        m.put("tags", tags);
        m.put("favorite", favorite);
        m.put("runCount", r.get("run_count") instanceof Number n ? n.intValue() : 0);
        m.put("lastRunAt", toInstant(r.get("last_run_at")));
        m.put("schedule", null);
        m.put("versions", versions);
        return m;
    }

    private static String buildWarehouseId(Object cidObj, Object catalogObj)
    {
        String cid = str(cidObj).trim();
        if (cid.isEmpty()) {
            return null;
        }
        String cat = str(catalogObj).trim();
        return cat.isEmpty() ? "cid-" + cid : "cid-" + cid + "-" + cat;
    }

    private static String str(Object o)
    {
        return o == null ? "" : o.toString();
    }

    private static Instant toInstant(Object v)
    {
        return switch (v) {
            case Instant i -> i;
            case Timestamp ts -> ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
            case LocalDateTime ldt -> ldt.toInstant(ZoneOffset.UTC);
            case OffsetDateTime odt -> odt.toInstant();
            case null, default -> null;
        };
    }
}
