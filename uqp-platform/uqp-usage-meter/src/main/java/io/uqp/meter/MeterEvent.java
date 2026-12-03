package io.uqp.meter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A completion record reduced to what metering needs (LLD §3.4, §4.3).
 *
 * <p>{@code resourceGroup} is null when the query did not come through the analytic gateway (no
 * {@code uqp.rg} tag, or the website entry). Such records hold no slot and are charged to no group.
 */
record MeterEvent(
        String queryId,
        String meter,
        String resourceGroup,
        String account,
        String sparkPool,
        long usageMs,
        Instant endTime)
{
    static final String CPU = "cpu";
    static final String SPARK = "spark";
    static final String NONE = "none";

    // Exact decimals: the Trino listener writes durations as seconds with nine fraction digits.
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final BigDecimal EPOCH_MILLIS_FLOOR = BigDecimal.valueOf(100_000_000_000L);

    boolean analytic()
    {
        return resourceGroup != null;
    }

    /**
     * Parses a record from {@code uqp-audit-trino} or {@code uqp-audit-adapter}.
     *
     * @param fallbackEnd end time used when the record carries none (the Kafka record time)
     */
    static MeterEvent parse(String json, Instant fallbackEnd)
            throws FormatException
    {
        if (json == null || json.isBlank()) {
            throw new FormatException("empty record");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        }
        catch (JsonProcessingException e) {
            throw new FormatException("invalid JSON: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw new FormatException("record is not a JSON object");
        }
        JsonNode payload = root.has("eventPayload") ? root.get("eventPayload") : root;
        try {
            return payload.has("metadata") && payload.has("statistics")
                    ? trino(payload, fallbackEnd)
                    : adapter(payload, fallbackEnd);
        }
        catch (RuntimeException e) {
            // One unreadable record must not stop metering.
            throw new FormatException("unreadable record: " + e);
        }
    }

    // Trino's own Kafka event listener (QueryCompletedEvent).
    private static MeterEvent trino(JsonNode p, Instant fallbackEnd)
            throws FormatException
    {
        String queryId = required(p.path("metadata"), "queryId");
        String rg = "";
        String workload = "";
        String pool = "";
        // The last occurrence wins: the gateway appends its uqp.* tags after the client's own tags.
        for (JsonNode tag : p.path("context").path("clientTags")) {
            String t = tag.asText("");
            int eq = t.indexOf('=');
            String value = eq < 0 ? "" : t.substring(eq + 1).trim();
            switch (eq < 0 ? "" : t.substring(0, eq).trim()) {
                case "uqp.rg" -> rg = value;
                case "uqp.wl" -> workload = value;
                case "uqp.pool" -> pool = value;
                default -> { }
            }
        }
        Instant end = firstInstant(p, fallbackEnd, "endTime");
        if (rg.isEmpty() || "SERVING".equalsIgnoreCase(workload)) {
            return new MeterEvent(queryId, CPU, null, "", "", 0, end);
        }
        String account = required(p.path("context"), "user");
        return new MeterEvent(queryId, CPU, rg, account, pool, cpuTimeMs(p.path("statistics").path("cpuTime")), end);
    }

    // uqp-adapter COMPLETED record; reads both the current fields and the LLD §4.3 ones.
    private static MeterEvent adapter(JsonNode p, Instant fallbackEnd)
            throws FormatException
    {
        String type = firstText(p, "recordType", "eventType");
        String meter = "SPARK".equalsIgnoreCase(text(p, "engine")) ? SPARK : NONE;
        Instant end = firstInstant(p, fallbackEnd, "endTime", "timestamp", "recordTime");
        if (!type.isEmpty() && !"COMPLETED".equalsIgnoreCase(type)) {
            return new MeterEvent(text(p, "queryId"), meter, null, "", "", 0, end);
        }
        String queryId = required(p, "queryId");
        String rg = text(p, "resourceGroup");
        boolean website = "serving".equalsIgnoreCase(text(p, "usage"))
                || "serving".equalsIgnoreCase(text(p, "entry"))
                || "SERVING".equalsIgnoreCase(text(p, "workload"));
        if (rg.isEmpty() || website) {
            return new MeterEvent(queryId, meter, null, "", "", 0, end);
        }
        String account = firstText(p, "account", "user");
        if (account.isEmpty()) {
            throw new FormatException("adapter record without account");
        }
        long usage = SPARK.equals(meter) ? sparkOccupancyMs(p) : 0;
        return new MeterEvent(queryId, meter, rg, account, text(p, "sparkPool"), usage, end);
    }

    /**
     * Spark is charged for pool occupancy whatever the outcome (HLD §5.2): {@code usageMs} (LLD §4.3)
     * when sent, else execution time when the adapter reported one, else submit-to-end wall time.
     */
    private static long sparkOccupancyMs(JsonNode p)
    {
        for (String field : List.of("usageMs", "sparkExecTimeMs", "elapsedMs", "wallTimeMs")) {
            long ms = wholeMillis(p.path(field));
            if (ms > 0) {
                return ms;
            }
        }
        return 0;
    }

    /** Trino writes {@code java.time.Duration} as decimal seconds (e.g. {@code 24000.000000000}) at any size. */
    static long cpuTimeMs(JsonNode node)
            throws FormatException
    {
        // scaleByPowerOfTen only moves the scale; movePointRight would expand 1e999999999 digit by digit.
        BigDecimal ms;
        if (node.isNumber()) {
            ms = node.decimalValue().scaleByPowerOfTen(3);
        }
        else if (node.isTextual()) {
            ms = textDurationMs(node.asText().trim());
        }
        else {
            throw new FormatException("statistics.cpuTime missing or not a duration");
        }
        if (ms.signum() < 0 || intDigits(ms) > 18) {
            throw new FormatException("statistics.cpuTime out of range");
        }
        return intDigits(ms) < 0 ? 0 : ms.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    // Digits before the decimal point (negative for values below 0.1), without expanding the number.
    private static long intDigits(BigDecimal v)
    {
        return (long) v.precision() - v.scale();
    }

    // A bare number is seconds; ISO-8601 (PT1.5S); otherwise a number with a unit, parsed as Trino does (350ms, 2.50s, 1.50h).
    private static BigDecimal textDurationMs(String s)
            throws FormatException
    {
        try {
            if (NUMBER.matcher(s).matches()) {
                return new BigDecimal(s).scaleByPowerOfTen(3);
            }
            if (s.startsWith("P") || s.startsWith("p")) {
                Duration d = Duration.parse(s);
                return BigDecimal.valueOf(d.getSeconds()).scaleByPowerOfTen(3).add(BigDecimal.valueOf(d.getNano()).scaleByPowerOfTen(-6));
            }
            return BigDecimal.valueOf(io.airlift.units.Duration.valueOf(s).toMillis());
        }
        catch (DateTimeParseException | IllegalArgumentException e) {
            throw new FormatException("bad duration: " + abbreviate(s));
        }
    }

    private static Instant firstInstant(JsonNode p, Instant fallback, String... fields)
    {
        for (String field : fields) {
            Instant t = instant(p.path(field));
            if (t != null) {
                return t;
            }
        }
        return fallback;
    }

    // ISO-8601 instant or offset date-time, epoch seconds (decimal) or epoch millis; null when absent or invalid.
    static Instant instant(JsonNode node)
    {
        try {
            if (node.isNumber()) {
                return epoch(node.decimalValue());
            }
            if (!node.isTextual() || node.asText().isBlank()) {
                return null;
            }
            String s = node.asText().trim();
            if (NUMBER.matcher(s).matches()) {
                return epoch(new BigDecimal(s));
            }
            try {
                return Instant.parse(s);
            }
            catch (DateTimeParseException e) {
                return OffsetDateTime.parse(s).toInstant();
            }
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    // Epoch seconds of real dates are ~1.7e9 and epoch millis ~1.7e12, so the two cannot be confused.
    private static Instant epoch(BigDecimal v)
    {
        BigDecimal ms = v.compareTo(EPOCH_MILLIS_FLOOR) < 0 ? v.scaleByPowerOfTen(3) : v;
        if (ms.signum() <= 0 || intDigits(ms) < 1 || intDigits(ms) > 15) {
            return null;
        }
        return Instant.ofEpochMilli(ms.setScale(0, RoundingMode.HALF_UP).longValueExact());
    }

    // Lenient whole milliseconds for adapter counters: 0 when absent, invalid or negative.
    private static long wholeMillis(JsonNode node)
    {
        String s = node.isNumber() || node.isTextual() ? node.asText().trim() : "";
        if (!NUMBER.matcher(s).matches()) {
            return 0;
        }
        BigDecimal v = new BigDecimal(s);
        return intDigits(v) < 0 || intDigits(v) > 18 ? 0 : v.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static String text(JsonNode node, String field)
    {
        JsonNode v = node.path(field);
        return v.isValueNode() && !v.isNull() ? v.asText("").trim() : "";
    }

    private static String firstText(JsonNode node, String... fields)
    {
        for (String field : fields) {
            String v = text(node, field);
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static String required(JsonNode node, String field)
            throws FormatException
    {
        String v = text(node, field);
        if (v.isEmpty()) {
            throw new FormatException("missing " + field);
        }
        return v;
    }

    private static String abbreviate(String s)
    {
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }

    /** A record that cannot be metered; it is counted and skipped, never retried. */
    static final class FormatException
            extends Exception
    {
        FormatException(String message)
        {
            super(message, null, false, false);
        }
    }
}
