package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Shared JDBI persistence helpers used across bounded-context stores to enforce tenant-scoped checks
 * and uniform JSON / Timestamp conversions without duplicating boilerplate.
 */
public final class StoreSupport
{
    private StoreSupport() {}

    public static String newId(String prefix)
    {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static void deleteById(Jdbi jdbi, String table, String tenant, String id, String notFoundMsg)
    {
        jdbi.useHandle(h -> {
            int n = h.createUpdate("DELETE FROM " + table + " WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound(notFoundMsg);
            }
        });
    }

    public static void requireExists(Handle h, String table, String id, String tenant, String msg)
    {
        int n = h.createQuery("SELECT COUNT(*) FROM " + table + " WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapTo(Integer.class).one();
        if (n == 0) {
            throw WorkspaceApiException.notFound(msg);
        }
    }

    public static String requireName(String s, String label)
    {
        if (s == null || s.trim().isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_NAME", label + "不能为空");
        }
        return s.trim();
    }

    public static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    public static String nonNull(String s) { return s == null ? "" : s; }
    public static String nonBlank(String s, String fallback) { return (s == null || s.isBlank()) ? fallback : s.trim(); }
    public static String blankToNull(String s) { return (s == null || s.isBlank()) ? null : s.trim(); }
    public static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
    public static Timestamp ts(Instant i) { return Timestamp.from(i); }
    public static long num(Object o) { return o instanceof Number n ? n.longValue() : 0L; }

    public static String truncate(String s, int max)
    {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    public static String toJsonArray(JsonNode node)
    {
        if (node == null || !node.isArray()) return "[]";
        return WorkspaceJson.write(node);
    }

    public static String toJsonObject(JsonNode node)
    {
        if (node == null || !node.isObject()) return "{}";
        return WorkspaceJson.write(node);
    }

    public static Object parseJsonOr(Object raw, Object fallback)
    {
        if (raw == null) return fallback;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return fallback;
        JsonNode n = WorkspaceJson.tryParse(s);
        return n == null ? fallback : n;
    }

    public static Instant requireVersionTime(JsonNode value)
    {
        try {
            return Instant.parse(value.asText(""));
        }
        catch (DateTimeParseException ignored) {
            throw WorkspaceApiException.badRequest("INVALID_VERSION", "请提供服务端返回的版本时间");
        }
    }

    public static Instant toInstant(Object o)
    {
        if (o == null) return null;
        if (o instanceof Instant i) return i;
        if (o instanceof Timestamp t) return t.toInstant();
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        if (o instanceof LocalDateTime ldt) return ldt.toInstant(ZoneOffset.UTC);
        return null;
    }
}
