package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.http.Json;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.Update;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Writes one row of {@code uqp_console_audit} per change, inside the same transaction as the change when it is a
 * database write. Secret values (passwords, secrets, tokens, keys) are replaced by {@code ***} before storing. The
 * same rows are the change log that objects are restored from (LLD 6.4): a change stores the object before and after
 * in the API's shape, and the tenant it belongs to, so a tenant admin sees his own tenants' changes.
 *
 * <p>Target types: tenant, tenant-admin, tenant-member, resource-group, rule, quota-override, usage, slot, spark-pool,
 * guard-rule, adapter-cap, adapter-group, query-ceiling, allowed-network, trino-backend, trino-backstop, service-account,
 * token, serving-grant, person-revocation, datasource.
 * Actions: CREATE, UPDATE, DELETE, RESTORE, ISSUE, REVOKE, USAGE_RESET, SLOT_RELEASE, ACTIVATE, DEACTIVATE, SET_SECRET,
 * APPLY.
 */
public final class AuditLog
{
    public static final String MASK = "***";

    /** A platform-wide change (no tenant). */
    public void record(Handle handle, String operator, String action, String targetType, String targetId, Object detail)
    {
        recordFor(handle, null, operator, action, targetType, targetId, detail);
    }

    /** A change of one tenant's object (or of the tenant itself). */
    public void recordFor(Handle handle, String tenant, String operator, String action, String targetType, String targetId, Object detail)
    {
        insertFor(handle, tenant, operator, action, targetType, targetId, detail).execute();
    }

    Update insertFor(Handle handle, String tenant, String operator, String action, String targetType, String targetId, Object detail)
    {
        return handle.createUpdate("""
                        INSERT INTO uqp_console_audit (operator, action, target_type, target_id, detail_json, tenant, created_at)
                        VALUES (:operator, :action, :targetType, :targetId, :detail, :tenant, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        """)
                .bind("operator", operator == null ? "unknown" : operator)
                .bind("action", action)
                .bind("targetType", targetType)
                .bind("targetId", targetId == null ? null : abbreviate(targetId, 255))
                .bind("detail", maskedJson(detail))
                .bind("tenant", tenant);
    }

    static String maskedJson(Object detail)
    {
        return detail == null ? null : Json.write(mask(Json.MAPPER.valueToTree(detail)));
    }

    /** The usual detail of a change: the object before and after (either may be null). */
    public static Map<String, Object> change(Object before, Object after)
    {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("before", before);
        detail.put("after", after);
        return detail;
    }

    /** A copy of the JSON with every secret-looking field replaced by {@code ***}. */
    public static JsonNode mask(JsonNode node)
    {
        if (node == null) {
            return null;
        }
        if (node.isObject()) {
            ObjectNode out = Json.MAPPER.createObjectNode();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                JsonNode value = e.getValue();
                if (isSecretKey(e.getKey()) && value != null && !value.isNull()) {
                    out.put(e.getKey(), MASK);
                }
                else {
                    out.set(e.getKey(), mask(value));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = Json.MAPPER.createArrayNode();
            node.forEach(child -> out.add(mask(child)));
            return out;
        }
        return node;
    }

    static boolean isSecretKey(String key)
    {
        String k = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return k.equals("token")
                || k.endsWith("password")
                || k.endsWith("passwd")
                || k.endsWith("secret")
                || k.endsWith("apikey")
                || k.endsWith("privatekey")
                || k.endsWith("credential")
                || k.endsWith("credentials")
                || k.equals("ciphertext");
    }

    private static String abbreviate(String s, int max)
    {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
