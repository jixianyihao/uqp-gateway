package io.uqp.console.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Turns database rows (snake_case columns, JSON kept in TEXT columns, zone-less TIMESTAMP(3)) into API values
 * (camelCase, real JSON, ISO-8601 instants in UTC).
 *
 * <p>Every TIMESTAMP(3) in {@code uqp_gateway} is UTC wall-clock time: the console's JDBC session runs in UTC and the
 * gateways read these columns as UTC (UqpAnalyticConfigStore#toInstant).
 */
public final class Rows
{
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private Rows() {}

    /** {@code account_cpu_1d_sec} becomes {@code accountCpu1dSec}. */
    public static String camel(String column)
    {
        StringBuilder sb = new StringBuilder(column.length());
        boolean upperNext = false;
        for (char c : column.toCharArray()) {
            if (c == '_') {
                upperNext = !sb.isEmpty();
                continue;
            }
            sb.append(upperNext ? Character.toUpperCase(c) : c);
            upperNext = false;
        }
        return sb.toString();
    }

    /** All columns renamed to camelCase with API values; binary columns are left out. */
    public static Map<String, Object> camelize(Map<String, Object> row)
    {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((column, value) -> {
            if (!(value instanceof byte[])) {
                out.put(camel(column), value(value));
            }
        });
        return out;
    }

    /** Date-times become UTC instants; everything else is returned as is. */
    public static Object value(Object value)
    {
        return switch (value) {
            case LocalDateTime ldt -> ldt.toInstant(ZoneOffset.UTC);
            case java.sql.Timestamp ts -> ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
            case OffsetDateTime odt -> odt.toInstant();
            case null, default -> value;
        };
    }

    public static Instant instant(Object value)
    {
        return value(value) instanceof Instant i ? i : null;
    }

    /** Trimmed text, or null when absent or blank (as the gateway reads optional names). */
    public static String text(Object value)
    {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    public static Integer intOrNull(Object value)
    {
        return value instanceof Number n ? n.intValue() : null;
    }

    public static int intOr(Object value, int fallback)
    {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    public static Long longOrNull(Object value)
    {
        return value instanceof Number n ? n.longValue() : null;
    }

    public static boolean bool(Object value)
    {
        return switch (value) {
            case Boolean b -> b;
            case Number n -> n.intValue() != 0;
            case String s -> "1".equals(s.trim()) || "true".equalsIgnoreCase(s.trim());
            case null, default -> false;
        };
    }

    /**
     * A JSON string list kept in a TEXT column, read exactly as the gateway reads it
     * (UqpAnalyticConfigStore#parseStringList): missing, blank or malformed text is an empty list.
     */
    public static List<String> stringList(Object jsonText)
    {
        String text = jsonText == null ? null : jsonText.toString();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = Json.MAPPER.readValue(text, STRING_LIST);
            return parsed == null ? List.of() : parsed.stream().filter(Objects::nonNull).toList();
        }
        catch (Exception e) {
            return List.of();
        }
    }

    /**
     * A JSON string list read exactly as the gateway's config loader reads it (UqpAnalyticConfigStore#stringList):
     * missing or blank text is an empty list; null and blank elements are dropped; text that is not a JSON array, or a
     * non-empty array that holds only blank values, is unreadable (empty Optional) and the gateway skips the row.
     */
    public static Optional<List<String>> strictStringList(Object jsonText, UnaryOperator<String> normalize)
    {
        String text = text(jsonText);
        if (text == null) {
            return Optional.of(List.of());
        }
        JsonNode root = Json.tryParse(text);
        if (root == null || !root.isArray()) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode element : root) {
            String value = element.isNull() ? "" : element.asText("").trim();
            if (!value.isEmpty()) {
                out.add(normalize.apply(value));
            }
        }
        if (out.isEmpty() && !root.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(out));
    }

    /** A JSON array kept in a TEXT column as a real JSON array; anything else becomes {@code []}. */
    public static JsonNode jsonArray(Object jsonText)
    {
        JsonNode node = Json.tryParse(jsonText == null ? null : jsonText.toString());
        return node != null && node.isArray() ? node : Json.MAPPER.createArrayNode();
    }

    /** A list of strings as JSON text for a TEXT column. */
    public static String toJsonText(List<String> values)
    {
        return Json.write(values == null ? List.of() : new ArrayList<>(values));
    }
}
