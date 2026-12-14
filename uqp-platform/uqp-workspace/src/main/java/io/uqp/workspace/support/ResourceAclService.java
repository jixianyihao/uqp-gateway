package io.uqp.workspace.support;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Unified resource-level RBAC service backed by {@code ws_acl}.
 * Generic V2 resources. Jobs and saved queries each require their own access rules.
 * with {@code VIEWER} / {@code EDITOR} / {@code OWNER} (backward-compatible with {@code VIEW} / {@code EDIT} / {@code MANAGE}).
 */
public final class ResourceAclService
{
    // Table identifiers come exclusively from this fixed registry. Jobs and saved queries use dedicated ACLs.
    private static final Map<String, String> TABLES = Map.ofEntries(
            Map.entry("dashboard", "ws_dashboard"),
            Map.entry("notebook", "ws_notebook"),
            Map.entry("alert", "ws_alert"),
            Map.entry("genie", "ws_genie_space"),
            Map.entry("model", "ws_registered_model"),
            Map.entry("experiment", "ws_ml_experiment"),
            Map.entry("serving_endpoint", "ws_serving_endpoint"),
            Map.entry("ai_endpoint", "ws_ai_endpoint"),
            Map.entry("prep_flow", "ws_prep_flow"),
            Map.entry("feature", "ws_feature_table"),
            Map.entry("ingestion", "ws_ingestion_pipeline"),
            Map.entry("agent", "ws_agent"));
    public static final Set<String> VALID_KINDS = TABLES.keySet();

    private final Jdbi jdbi;
    private final JobAccess jobs;

    public ResourceAclService(Jdbi jdbi)
    {
        this.jdbi = jdbi;
        this.jobs = new JobAccess(jdbi);
    }

    public JobAccess jobs()
    {
        return jobs;
    }

    public static int rank(String permission)
    {
        if (permission == null) return 0;
        return switch (permission.trim().toUpperCase(Locale.ROOT)) {
            case "VIEW", "VIEWER", "READ" -> 1;
            case "EDIT", "EDITOR", "WRITE" -> 2;
            case "OWNER", "MANAGE", "ADMIN" -> 3;
            default -> 0;
        };
    }

    public static String normalizePermission(String raw)
    {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "VIEW", "VIEWER", "READ" -> "VIEWER";
            case "EDIT", "EDITOR", "WRITE" -> "EDITOR";
            case "OWNER", "MANAGE", "ADMIN" -> "OWNER";
            default -> throw WorkspaceApiException.badRequest("INVALID_PERMISSION", "权限级别仅支持 VIEWER、EDITOR 或 OWNER");
        };
    }

    /**
     * Checks whether {@code account} holds at least {@code requiredPermission} on the resource.
     * Resource owners and tenant/platform admins always have full {@code OWNER} rights.
     * When no explicit ACL entries exist on a V2 resource, tenant members default to {@code VIEWER} (read)
     * while mutations ({@code EDITOR}/{@code OWNER}) require owner/admin or explicit ACL grant.
     */
    public void requireAccess(AuthenticatedUser user, String resourceKind, String resourceId, String requiredPermission)
    {
        validateKind(resourceKind);
        int needed = rank(normalizePermission(requiredPermission));
        jdbi.useHandle(h -> requireRank(h, user.tenant(), user.account(), RouteSupport.isTenantAdmin(user),
                resourceKind, resourceId, needed, false));
    }

    /** Resolve all list permissions in a single call, including rows with no explicit ACL. */
    public List<Map<String, Object>> visible(AuthenticatedUser user, String kind, List<Map<String, Object>> rows)
    {
        validateKind(kind);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> ids = rows.stream().map(r -> (String) r.get("id")).distinct().toList();
        Map<String, Integer> ranks = jdbi.withHandle(h -> ranks(h, user.tenant(), user.account(),
                RouteSupport.isTenantAdmin(user), kind, ids));
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            int level = ranks.getOrDefault(row.get("id"), 0);
            if (level > 0) {
                var item = new LinkedHashMap<>(row);
                item.put("canEdit", level >= 2);
                item.put("canDelete", level >= 3);
                result.add(item);
            }
        }
        return result;
    }

    private static Map<String, Integer> ranks(Handle h, String tenant, String actor, boolean admin, String kind, List<String> ids)
    {
        String sql = """
                SELECT r.id, r.owner, a.id AS grant_id, a.grantee_kind, a.grantee_id, a.permission
                FROM %s r LEFT JOIN ws_acl a
                  ON a.tenant = r.tenant AND a.resource_kind = :kind AND a.resource_id = r.id
                WHERE r.tenant = :tenant AND r.id IN (<ids>)
                """.formatted(TABLES.get(kind));
        Map<String, Integer> result = new LinkedHashMap<>();
        h.createQuery(sql).bind("tenant", tenant).bind("kind", kind).bindList("ids", ids).mapToMap().forEach(row -> {
            boolean manager = admin || actor.equals(row.get("owner"));
            boolean matches = ("USER".equals(row.get("grantee_kind")) && actor.equals(row.get("grantee_id")))
                    || ("TENANT".equals(row.get("grantee_kind")) && tenant.equals(row.get("grantee_id")));
            int level = manager ? 3 : row.get("grant_id") == null ? 1 : matches ? rank((String) row.get("permission")) : 0;
            result.merge((String) row.get("id"), level, Math::max);
        });
        return result;
    }

    private static void requireRank(Handle h, String tenant, String actor, boolean admin, String kind, String id, int needed, boolean lock)
    {
        if (lock) {
            h.createQuery("SELECT id FROM " + TABLES.get(kind) + " WHERE id = :id AND tenant = :tenant FOR UPDATE")
                    .bind("id", id).bind("tenant", tenant).mapTo(String.class).findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("找不到该资源"));
        }
        Integer level = ranks(h, tenant, actor, admin, kind, List.of(id)).get(id);
        if (level == null) {
            throw WorkspaceApiException.notFound("找不到该资源");
        }
        if (level < needed) {
            throw WorkspaceApiException.forbidden("RESOURCE_FORBIDDEN", "当前账号没有该资源的操作权限");
        }
    }

    public List<Map<String, Object>> listAcl(AuthenticatedUser user, String kind, String id)
    {
        validateKind(kind);
        return jdbi.inTransaction(h -> {
            requireRank(h, user.tenant(), user.account(), RouteSupport.isTenantAdmin(user), kind, id, 3, true);
            return entries(h, user.tenant(), kind, id);
        });
    }

    private static List<Map<String, Object>> entries(Handle h, String tenant, String resourceKind, String resourceId)
    {
        return h.createQuery("""
                        SELECT id, grantee_kind, grantee_id, permission, granted_by, created_at
                        FROM ws_acl
                        WHERE tenant = :tenant AND resource_kind = :kind AND resource_id = :rid
                        ORDER BY created_at ASC
                        """)
                .bind("tenant", tenant)
                .bind("kind", resourceKind)
                .bind("rid", resourceId)
                .mapToMap()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", r.get("id"));
                    m.put("granteeKind", r.get("grantee_kind"));
                    m.put("granteeId", r.get("grantee_id"));
                    m.put("permission", r.get("permission"));
                    m.put("grantedBy", r.get("granted_by"));
                    m.put("createdAt", r.get("created_at"));
                    return m;
                })
                .list();
    }

    public List<Map<String, Object>> replaceAcl(
            String tenant,
            String actor,
            boolean isAdmin,
            String resourceKind,
            String resourceId,
            List<Map<String, String>> entries)
    {
        validateKind(resourceKind);
        return jdbi.inTransaction(h -> {
            requireRank(h, tenant, actor, isAdmin, resourceKind, resourceId, 3, true);
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :tenant AND resource_kind = :kind AND resource_id = :rid")
                    .bind("tenant", tenant)
                    .bind("kind", resourceKind)
                    .bind("rid", resourceId)
                    .execute();
            for (Map<String, String> entry : entries) {
                String gKind = entry.getOrDefault("granteeKind", "USER").trim().toUpperCase(Locale.ROOT);
                String gId = entry.getOrDefault("granteeId", "").trim();
                if (gId.isEmpty() || !Set.of("USER", "TENANT").contains(gKind) || ("TENANT".equals(gKind) && !tenant.equals(gId))) {
                    throw WorkspaceApiException.badRequest("INVALID_ACL", "请指定有效账号或当前租户");
                }
                String perm = normalizePermission(entry.getOrDefault("permission", "VIEWER"));
                h.createUpdate("""
                        INSERT INTO ws_acl (id, tenant, resource_kind, resource_id, grantee_kind, grantee_id, permission, granted_by)
                        VALUES (:id, :tenant, :kind, :rid, :gk, :gid, :perm, :by)
                        ON CONFLICT (tenant, resource_kind, resource_id, grantee_kind, grantee_id)
                        DO UPDATE SET permission = EXCLUDED.permission, granted_by = EXCLUDED.granted_by
                        """)
                        .bind("id", "acl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                        .bind("tenant", tenant)
                        .bind("kind", resourceKind)
                        .bind("rid", resourceId)
                        .bind("gk", "TENANT".equals(gKind) ? "TENANT" : "USER")
                        .bind("gid", gId)
                        .bind("perm", perm)
                        .bind("by", actor)
                        .execute();
            }
            return entries(h, tenant, resourceKind, resourceId);
        });
    }

    private static void validateKind(String kind)
    {
        if (kind == null || !VALID_KINDS.contains(kind)) {
            throw WorkspaceApiException.badRequest("INVALID_RESOURCE_KIND", "不支持的资源类型：" + kind);
        }
    }
}
