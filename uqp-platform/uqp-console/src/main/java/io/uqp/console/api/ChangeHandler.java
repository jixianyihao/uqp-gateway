package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Query;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.console.http.Router.Access.ADMIN;

/**
 * 变更记录 (LLD 6.4, 11.3): every console change with the object before and after, newest first, and restoring one
 * object to its value before a chosen change. The value is written back through the object's normal save path, so
 * every save check runs and whoever may edit the object may restore it. Platform admins see every record; a tenant
 * admin sees the records of the tenants he administers and restores the objects he may edit.
 */
public final class ChangeHandler
{
    private final Jdbi jdbi;
    private final AuditLog audit;
    private final Restorers restorers;

    public ChangeHandler(Jdbi jdbi, AuditLog audit, Restorers restorers)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.restorers = restorers;
    }

    public void register(Router router)
    {
        router.get("/api/v1/changes", ADMIN, this::list)
                .post("/api/v1/changes/{id}/restore", ADMIN, this::restore);
    }

    /** {@code ?targetType=&targetId=&tenant=&limit=}: newest first. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String tenant = user.listFilter(req.query("tenant"));
        String targetType = req.query("targetType");
        String targetId = req.query("targetId");
        int limit = UsageHandler.limit(req, 200, 1000);
        return jdbi.withHandle(h -> {
            StringBuilder sql = new StringBuilder("SELECT * FROM uqp_console_audit WHERE 1 = 1");
            if (targetType != null) {
                sql.append(" AND target_type = :type");
            }
            if (targetId != null) {
                sql.append(" AND target_id = :id");
            }
            if (tenant != null) {
                sql.append(" AND tenant = :tenant");
            }
            else if (!user.platformAdmin()) {
                sql.append(" AND tenant IN (<tenants>)");
            }
            sql.append(" ORDER BY id DESC LIMIT :limit");
            Query q = h.createQuery(sql.toString()).bind("limit", limit);
            if (targetType != null) {
                q.bind("type", targetType);
            }
            if (targetId != null) {
                q.bind("id", targetId);
            }
            if (tenant != null) {
                q.bind("tenant", tenant);
            }
            else if (!user.platformAdmin()) {
                q.bindList("tenants", List.copyOf(user.tenants()));
            }
            List<Map<String, Object>> entries = new ArrayList<>();
            q.mapToMap().forEach(row -> entries.add(entry(user, row)));
            return Map.of("entries", entries);
        });
    }

    private Map<String, Object> entry(ConsoleUser user, Map<String, Object> row)
    {
        JsonNode detail = row.get("detail_json") == null ? null : Json.tryParse(row.get("detail_json").toString());
        String action = String.valueOf(row.get("action"));
        String type = String.valueOf(row.get("target_type"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Rows.longOrNull(row.get("id")));
        m.put("operator", row.get("operator"));
        m.put("action", action);
        m.put("targetType", type);
        m.put("targetId", row.get("target_id"));
        m.put("tenant", row.get("tenant"));
        m.put("detail", detail != null ? detail : row.get("detail_json"));
        m.put("restorable", restorable(user, action, type, detail));
        m.put("createdAt", Rows.instant(row.get("created_at")));
        return m;
    }

    /**
     * A create, update or delete with a before/after record, of a kind with a restore path for that change, that this
     * user may edit, and with no masked secret in it.
     */
    boolean restorable(ConsoleUser user, String action, String type, JsonNode detail)
    {
        Restorers.Entry entry = restorers.forType(type).orElse(null);
        return entry != null
                && entry.actions().contains(action)
                && (!platformOnly(entry, type, detail) || user.platformAdmin())
                && detail != null && detail.has("before") && detail.has("after")
                && !containsMask(detail.get("before"));
    }

    /** Puts the object back to its value before change {id}. */
    private Object restore(Request req)
    {
        long id;
        try {
            id = Long.parseLong(req.path("id"));
        }
        catch (NumberFormatException e) {
            throw ApiException.notFound("没有这条变更记录");
        }
        ConsoleUser user = req.user();
        return jdbi.inTransaction(h -> {
            Map<String, Object> row = h.createQuery("SELECT * FROM uqp_console_audit WHERE id = :id")
                    .bind("id", id)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> ApiException.notFound("没有这条变更记录"));
            String tenant = Rows.text(row.get("tenant"));
            if (!user.platformAdmin() && (tenant == null || !user.canSee(tenant))) {
                throw ApiException.forbidden("NOT_YOUR_TENANT", "这条变更记录不属于你管理的租户");
            }
            String action = String.valueOf(row.get("action"));
            String type = String.valueOf(row.get("target_type"));
            String targetId = Rows.text(row.get("target_id"));
            JsonNode detail = row.get("detail_json") == null ? null : Json.tryParse(row.get("detail_json").toString());
            Restorers.Entry entry = restorers.forType(type).orElse(null);
            if (entry != null && platformOnly(entry, type, detail) && !user.platformAdmin()) {
                throw ApiException.forbidden("PLATFORM_ADMIN_ONLY", "这类内容只有平台管理员能改，所以也只有平台管理员能恢复");
            }
            if (targetId == null || !restorable(user, action, type, detail)) {
                throw ApiException.conflict("NOT_RESTORABLE", detail != null && containsMask(detail.get("before"))
                        ? "这条记录里有隐去的密码等敏感内容，不能恢复"
                        : "这条记录不能在这里恢复：它不是对象的改动，或者这类改动没有恢复的办法");
            }
            JsonNode before = detail.get("before");
            entry.restorer().restore(h, user, targetId, before.isNull() ? null : before);
            Map<String, Object> marker = new LinkedHashMap<>();
            marker.put("fromChange", id);
            marker.put("value", before.isNull() ? null : before);
            audit.recordFor(h, tenant, user.account(), "RESTORE", type, targetId, marker);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("targetType", type);
            out.put("targetId", targetId);
            out.put("fromChange", id);
            out.put("removed", before.isNull());
            return out;
        });
    }

    private static boolean platformOnly(Restorers.Entry entry, String type, JsonNode detail)
    {
        if (entry.platformOnly()) {
            return true;
        }
        if (detail == null) {
            return false;
        }
        if (QuotaOverrideHandler.TARGET.equals(type)
                && (detail.path("before").hasNonNull("extraConcurrency") || detail.path("after").hasNonNull("extraConcurrency"))) {
            return true;
        }
        return ResourceGroupHandler.TARGET.equals(type)
                && (detail.path("before").path("isDefault").asBoolean(false) || detail.path("after").path("isDefault").asBoolean(false));
    }

    static boolean containsMask(JsonNode node)
    {
        if (node == null) {
            return false;
        }
        if (node.isTextual()) {
            return AuditLog.MASK.equals(node.asText());
        }
        for (JsonNode child : node) {
            if (containsMask(child)) {
                return true;
            }
        }
        return false;
    }
}
