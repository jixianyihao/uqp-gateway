package io.uqp.adapter;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.client.ClientStandardTypes;
import io.trino.client.ClientTypeSignature;
import io.trino.client.Column;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.SQLException;
import java.sql.Struct;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.trino.client.ClientTypeSignatureParameter.ofLong;

/**
 * Trino client type of one result column: the trino-client {@link Column} Trino clients parse
 * ({@code name}, {@code type}, {@code typeSignature} with its arguments) and the JSON value
 * encoding they expect for that type.
 */
public record TrinoType(TrinoType.Kind kind, int precision, int scale)
{
    public enum Kind
    {
        BIGINT, INTEGER, SMALLINT, TINYINT, DOUBLE, REAL, BOOLEAN, DECIMAL, VARCHAR, DATE, TIME, TIMESTAMP, TIMESTAMP_TZ, VARBINARY
    }

    public static final TrinoType BIGINT = new TrinoType(Kind.BIGINT, 0, 0);
    public static final TrinoType INTEGER = new TrinoType(Kind.INTEGER, 0, 0);
    public static final TrinoType SMALLINT = new TrinoType(Kind.SMALLINT, 0, 0);
    public static final TrinoType TINYINT = new TrinoType(Kind.TINYINT, 0, 0);
    public static final TrinoType DOUBLE = new TrinoType(Kind.DOUBLE, 0, 0);
    public static final TrinoType REAL = new TrinoType(Kind.REAL, 0, 0);
    public static final TrinoType BOOLEAN = new TrinoType(Kind.BOOLEAN, 0, 0);
    public static final TrinoType VARCHAR = new TrinoType(Kind.VARCHAR, 0, 0);
    public static final TrinoType DATE = new TrinoType(Kind.DATE, 0, 0);
    public static final TrinoType VARBINARY = new TrinoType(Kind.VARBINARY, 0, 0);

    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    private static final int DEFAULT_FRACTION_DIGITS = 3;
    private static final int MAX_FRACTION_DIGITS = 9;
    static final int MAX_LOB_BYTES = 16 << 20;
    static final int MAX_CLOB_CHARS = 16 << 20;

    public static TrinoType decimal(int precision, int scale)
    {
        return new TrinoType(Kind.DECIMAL, precision, scale);
    }

    public static TrinoType time(int precision)
    {
        return new TrinoType(Kind.TIME, precision, 0);
    }

    public static TrinoType timestamp(int precision)
    {
        return new TrinoType(Kind.TIMESTAMP, precision, 0);
    }

    public static TrinoType timestampWithTimeZone(int precision)
    {
        return new TrinoType(Kind.TIMESTAMP_TZ, precision, 0);
    }

    /** Maps JDBC result metadata to the Trino type the adapter declares for the column. */
    public static TrinoType fromJdbc(int sqlType, int precision, int scale, boolean signed)
    {
        return switch (sqlType) {
            case Types.BIGINT -> signed ? BIGINT : decimal(20, 0);
            case Types.INTEGER -> signed ? INTEGER : BIGINT;
            case Types.SMALLINT, Types.TINYINT -> INTEGER;
            case Types.DOUBLE, Types.FLOAT, Types.REAL -> DOUBLE;
            case Types.DECIMAL, Types.NUMERIC -> (precision >= 1 && precision <= 38 && scale >= 0 && scale <= precision)
                    ? decimal(precision, scale)
                    : VARCHAR;
            case Types.BOOLEAN -> BOOLEAN;
            case Types.BIT -> precision > 1 ? VARBINARY : BOOLEAN;
            case Types.DATE -> DATE;
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> time(fractionDigits(precision, scale, 8));
            case Types.TIMESTAMP -> timestamp(fractionDigits(precision, scale, 19));
            case Types.TIMESTAMP_WITH_TIMEZONE -> timestampWithTimeZone(fractionDigits(precision, scale, 19));
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> VARBINARY;
            default -> VARCHAR;
        };
    }

    public String displayName()
    {
        return switch (kind) {
            case BIGINT -> "bigint";
            case INTEGER -> "integer";
            case SMALLINT -> "smallint";
            case TINYINT -> "tinyint";
            case DOUBLE -> "double";
            case REAL -> "real";
            case BOOLEAN -> "boolean";
            case DECIMAL -> "decimal(" + precision + "," + scale + ")";
            case VARCHAR -> "varchar";
            case DATE -> "date";
            case TIME -> "time(" + precision + ")";
            case TIMESTAMP -> "timestamp(" + precision + ")";
            case TIMESTAMP_TZ -> "timestamp(" + precision + ") with time zone";
            case VARBINARY -> "varbinary";
        };
    }

    /** The {@code columns[]} entry of a Trino QueryResults response. */
    public Column column(String name)
    {
        return new Column(name, displayName(), typeSignature());
    }

    ClientTypeSignature typeSignature()
    {
        return switch (kind) {
            case DECIMAL -> new ClientTypeSignature(ClientStandardTypes.DECIMAL, List.of(ofLong(precision), ofLong(scale)));
            // Trino writes unbounded varchar as varchar(2147483647)
            case VARCHAR -> new ClientTypeSignature(ClientStandardTypes.VARCHAR, List.of(ofLong(ClientTypeSignature.VARCHAR_UNBOUNDED_LENGTH)));
            case TIME -> new ClientTypeSignature(ClientStandardTypes.TIME, List.of(ofLong(precision)));
            case TIMESTAMP -> new ClientTypeSignature(ClientStandardTypes.TIMESTAMP, List.of(ofLong(precision)));
            case TIMESTAMP_TZ -> new ClientTypeSignature(ClientStandardTypes.TIMESTAMP_WITH_TIME_ZONE, List.of(ofLong(precision)));
            default -> new ClientTypeSignature(displayName());
        };
    }

    /** Converts an engine value to the JSON value Trino clients decode for this type. */
    public Object encode(Object value)
    {
        if (value == null) {
            return null;
        }
        return switch (kind) {
            case BIGINT -> toLong(value);
            case INTEGER -> Math.toIntExact(toLong(value));
            case SMALLINT -> inRange(toLong(value), Short.MIN_VALUE, Short.MAX_VALUE);
            case TINYINT -> inRange(toLong(value), Byte.MIN_VALUE, Byte.MAX_VALUE);
            case DOUBLE -> toDouble(value);
            case REAL -> toFloat(value);
            case BOOLEAN -> toBoolean(value);
            case DECIMAL -> decimalText(value);
            case DATE -> dateText(value);
            case TIME -> timeText(value, precision);
            case TIMESTAMP -> timestampText(value, precision);
            case TIMESTAMP_TZ -> timestampWithZoneText(value, precision);
            case VARBINARY -> Base64.getEncoder().encodeToString(bytes(value));
            case VARCHAR -> text(value);
        };
    }

    /** Size of an encoded row in UTF-8 JSON, without serializing it. */
    public static long jsonBytes(List<Object> row)
    {
        if (row.isEmpty()) {
            return 2;
        }
        // "[" plus, per value, the value and the following "," or "]"
        long size = 1;
        for (Object v : row) {
            size += 1;
            if (v == null) {
                size += 4;
            }
            else if (v instanceof String s) {
                size += jsonStringBytes(s);
            }
            else {
                size += v.toString().length();
            }
        }
        return size;
    }

    static long jsonStringBytes(String s)
    {
        long size = 2;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20) {
                size += 6;
            }
            else if (c == '"' || c == '\\') {
                size += 2;
            }
            else if (c < 0x80) {
                size += 1;
            }
            else if (c < 0x800 || Character.isSurrogate(c)) {
                size += 2;
            }
            else {
                size += 3;
            }
        }
        return size;
    }

    private static int fractionDigits(int precision, int scale, int baseLength)
    {
        int detected = 0;
        if (scale > 0 && scale <= MAX_FRACTION_DIGITS) {
            detected = scale;
        }
        else if (precision > baseLength + 1) {
            detected = precision - baseLength - 1;
        }
        return Math.min(MAX_FRACTION_DIGITS, Math.max(DEFAULT_FRACTION_DIGITS, detected));
    }

    private static long toLong(Object v)
    {
        if (v instanceof BigInteger bi) {
            return bi.longValueExact();
        }
        if (v instanceof BigDecimal bd) {
            return bd.longValueExact();
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return Long.parseLong(text(v).trim());
    }

    private static double toDouble(Object v)
    {
        if (v instanceof Float f) {
            // keep the float's decimal form instead of its widened binary value
            return Double.parseDouble(f.toString());
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return Double.parseDouble(text(v).trim());
    }

    private static int inRange(long value, int min, int max)
    {
        if (value < min || value > max) {
            throw new ArithmeticException("value " + value + " out of range");
        }
        return (int) value;
    }

    private static float toFloat(Object v)
    {
        if (v instanceof Number n) {
            return n.floatValue();
        }
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return Float.parseFloat(text(v).trim());
    }

    private static boolean toBoolean(Object v)
    {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.doubleValue() != 0;
        }
        String s = text(v).trim();
        return s.equalsIgnoreCase("true") || s.equals("1");
    }

    private static String decimalText(Object v)
    {
        if (v instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        if (v instanceof Float f) {
            return new BigDecimal(f.toString()).toPlainString();
        }
        if (v instanceof Double d) {
            return BigDecimal.valueOf(d).toPlainString();
        }
        return text(v);
    }

    private static String dateText(Object v)
    {
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (v instanceof LocalDate d) {
            return d.toString();
        }
        LocalDateTime t = localDateTime(v);
        return t != null ? t.toLocalDate().toString() : text(v);
    }

    private static String timeText(Object v, int precision)
    {
        LocalTime t = null;
        if (v instanceof java.sql.Time time) {
            // java.sql.Time#toLocalTime drops the milliseconds
            t = time.toLocalTime().withNano((int) Math.floorMod(time.getTime(), 1000L) * 1_000_000);
        }
        else if (v instanceof LocalTime lt) {
            t = lt;
        }
        else if (v instanceof OffsetTime ot) {
            t = ot.toLocalTime();
        }
        else {
            LocalDateTime dt = localDateTime(v);
            if (dt != null) {
                t = dt.toLocalTime();
            }
        }
        return t != null ? formatTime(t, precision) : text(v);
    }

    private static String timestampText(Object v, int precision)
    {
        LocalDateTime t = localDateTime(v);
        return t != null ? formatDateTime(t, precision) : text(v);
    }

    private static String timestampWithZoneText(Object v, int precision)
    {
        if (v instanceof OffsetDateTime odt) {
            return formatDateTime(odt.toLocalDateTime(), precision) + " " + zoneText(odt.getOffset());
        }
        if (v instanceof ZonedDateTime zdt) {
            return formatDateTime(zdt.toLocalDateTime(), precision) + " " + zdt.getZone().getId();
        }
        Instant instant = null;
        if (v instanceof Instant i) {
            instant = i;
        }
        else if (v instanceof java.sql.Timestamp ts) {
            instant = ts.toInstant();
        }
        else if (v instanceof java.util.Date d) {
            instant = d.toInstant();
        }
        if (instant != null) {
            return formatDateTime(LocalDateTime.ofInstant(instant, ZoneOffset.UTC), precision) + " UTC";
        }
        return text(v);
    }

    private static String zoneText(ZoneOffset offset)
    {
        return offset.getTotalSeconds() == 0 ? "UTC" : offset.getId();
    }

    private static LocalDateTime localDateTime(Object v)
    {
        if (v instanceof LocalDateTime t) {
            return t;
        }
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof OffsetDateTime odt) {
            return odt.toLocalDateTime();
        }
        if (v instanceof ZonedDateTime zdt) {
            return zdt.toLocalDateTime();
        }
        if (v instanceof Instant i) {
            return LocalDateTime.ofInstant(i, ZoneOffset.UTC);
        }
        if (v instanceof java.sql.Date || v instanceof java.sql.Time) {
            return null;
        }
        if (v instanceof java.util.Date d) {
            return new java.sql.Timestamp(d.getTime()).toLocalDateTime();
        }
        return null;
    }

    static String formatDateTime(LocalDateTime t, int precision)
    {
        return t.toLocalDate() + " " + formatTime(t.toLocalTime(), precision);
    }

    static String formatTime(LocalTime t, int precision)
    {
        StringBuilder sb = new StringBuilder(18);
        twoDigits(sb, t.getHour()).append(':');
        twoDigits(sb, t.getMinute()).append(':');
        twoDigits(sb, t.getSecond());
        if (precision > 0) {
            // nine zero-padded digits, cut to the precision
            String nanos = Integer.toString(1_000_000_000 + t.getNano()).substring(1);
            sb.append('.').append(nanos, 0, Math.min(precision, MAX_FRACTION_DIGITS));
        }
        return sb.toString();
    }

    private static StringBuilder twoDigits(StringBuilder sb, int value)
    {
        if (value < 10) {
            sb.append('0');
        }
        return sb.append(value);
    }

    private static byte[] bytes(Object v)
    {
        if (v instanceof byte[] b) {
            return b;
        }
        if (v instanceof Blob blob) {
            try {
                long length = blob.length();
                if (length < 0) {
                    throw new IllegalStateException("Cannot read BLOB value: invalid length " + length);
                }
                if (length > MAX_LOB_BYTES) {
                    throw new IllegalStateException("BLOB value size " + length + " bytes exceeds maximum " + MAX_LOB_BYTES + " bytes");
                }
                return length == 0 ? new byte[0] : blob.getBytes(1, (int) length);
            }
            catch (SQLException e) {
                throw new IllegalStateException("Cannot read BLOB value: " + e.getMessage(), e);
            }
            finally {
                try {
                    blob.free();
                }
                catch (SQLException | RuntimeException ignored) {
                    // best effort; some JDBC drivers do not implement Blob.free()
                }
            }
        }
        return text(v).getBytes(StandardCharsets.UTF_8);
    }

    private static String text(Object v)
    {
        if (v instanceof String s) {
            return s;
        }
        if (v instanceof CharSequence cs) {
            return cs.toString();
        }
        if (v instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        if (v instanceof byte[] b) {
            return Base64.getEncoder().encodeToString(b);
        }
        if (v instanceof java.sql.Date || v instanceof LocalDate) {
            return dateText(v);
        }
        if (v instanceof java.sql.Time || v instanceof LocalTime || v instanceof OffsetTime) {
            return timeText(v, DEFAULT_FRACTION_DIGITS);
        }
        if (v instanceof OffsetDateTime || v instanceof ZonedDateTime) {
            return timestampWithZoneText(v, DEFAULT_FRACTION_DIGITS);
        }
        LocalDateTime t = localDateTime(v);
        if (t != null) {
            return formatDateTime(t, DEFAULT_FRACTION_DIGITS);
        }
        if (v instanceof Clob clob) {
            try {
                long length = clob.length();
                if (length < 0) {
                    throw new IllegalStateException("Cannot read CLOB value: invalid length " + length);
                }
                if (length > MAX_CLOB_CHARS) {
                    throw new IllegalStateException("CLOB value length " + length + " chars exceeds maximum " + MAX_CLOB_CHARS + " chars");
                }
                return length == 0 ? "" : clob.getSubString(1, (int) length);
            }
            catch (SQLException e) {
                throw new IllegalStateException("Cannot read CLOB value: " + e.getMessage(), e);
            }
            finally {
                try {
                    clob.free();
                }
                catch (SQLException | RuntimeException ignored) {
                    // best effort; some JDBC drivers do not implement Clob.free()
                }
            }
        }
        if (v instanceof InetAddress address) {
            return address.getHostAddress();
        }
        if (v instanceof java.sql.Array || v instanceof Struct || v instanceof Collection<?> || v instanceof Map<?, ?> || v.getClass().isArray()) {
            // arrays, maps and structs (Spark, ClickHouse) become JSON text
            try {
                return JSON.writeValueAsString(plain(v));
            }
            catch (JsonProcessingException e) {
                throw new IllegalStateException("Cannot write value as JSON: " + e.getOriginalMessage(), e);
            }
        }
        return String.valueOf(v);
    }

    /** A nested value as plain JSON-ready Java values: lists, string-keyed maps, numbers, booleans and text. */
    private static Object plain(Object v)
    {
        try {
            if (v == null || v instanceof Number || v instanceof Boolean || v instanceof String) {
                return v;
            }
            if (v instanceof java.sql.Array array) {
                return plain(array.getArray());
            }
            if (v instanceof Struct struct) {
                return plain(struct.getAttributes());
            }
            if (v instanceof byte[] || !v.getClass().isArray() && !(v instanceof Collection<?>) && !(v instanceof Map<?, ?>)) {
                return text(v);
            }
        }
        catch (SQLException e) {
            throw new IllegalStateException("Cannot read value: " + e.getMessage(), e);
        }
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((key, value) -> out.put(String.valueOf(plain(key)), plain(value)));
            return out;
        }
        List<Object> out = new ArrayList<>();
        if (v instanceof Collection<?> c) {
            c.forEach(e -> out.add(plain(e)));
        }
        else {
            for (int i = 0; i < java.lang.reflect.Array.getLength(v); i++) {
                out.add(plain(java.lang.reflect.Array.get(v, i)));
            }
        }
        return out;
    }
}
