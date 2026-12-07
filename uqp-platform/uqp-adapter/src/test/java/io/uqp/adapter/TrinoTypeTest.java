package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.client.ClientTypeSignatureParameter;
import io.trino.client.Column;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrinoTypeTest
{
    private static List<ClientTypeSignatureParameter> arguments(TrinoType type)
    {
        return type.column("c").getTypeSignature().getArguments();
    }

    private static ClientTypeSignatureParameter longArg(long value)
    {
        return ClientTypeSignatureParameter.ofLong(value);
    }

    @Test
    void columnsAreWrittenAsTrinoWritesThem()
            throws Exception
    {
        // the columns[] JSON Trino clients parse, unchanged from the hand-built version
        assertEquals("{\"name\":\"region\",\"type\":\"varchar\",\"typeSignature\":{\"rawType\":\"varchar\",\"arguments\":[{\"kind\":\"LONG\",\"value\":2147483647}]}}",
                AdapterServer.JSON.writeValueAsString(TrinoType.VARCHAR.column("region")));
        assertEquals("{\"name\":\"gmv\",\"type\":\"decimal(12,2)\",\"typeSignature\":{\"rawType\":\"decimal\",\"arguments\":[{\"kind\":\"LONG\",\"value\":12},{\"kind\":\"LONG\",\"value\":2}]}}",
                AdapterServer.JSON.writeValueAsString(TrinoType.decimal(12, 2).column("gmv")));
        assertEquals("{\"name\":\"ts\",\"type\":\"timestamp(6) with time zone\",\"typeSignature\":{\"rawType\":\"timestamp with time zone\",\"arguments\":[{\"kind\":\"LONG\",\"value\":6}]}}",
                AdapterServer.JSON.writeValueAsString(TrinoType.timestampWithTimeZone(6).column("ts")));
        assertEquals("{\"name\":\"t\",\"type\":\"time(3)\",\"typeSignature\":{\"rawType\":\"time\",\"arguments\":[{\"kind\":\"LONG\",\"value\":3}]}}",
                AdapterServer.JSON.writeValueAsString(TrinoType.time(3).column("t")));
        assertEquals("{\"name\":\"n\",\"type\":\"bigint\",\"typeSignature\":{\"rawType\":\"bigint\",\"arguments\":[]}}",
                AdapterServer.JSON.writeValueAsString(TrinoType.BIGINT.column("n")));
    }

    @Test
    void varcharCarriesItsLengthArgument()
    {
        // Trino-jdbc reads typeSignature.arguments[0] for varchar
        Column column = TrinoType.VARCHAR.column("region");
        assertEquals("region", column.getName());
        assertEquals("varchar", column.getType());
        assertEquals("varchar", column.getTypeSignature().getRawType());
        assertEquals(List.of(longArg(2147483647L)), arguments(TrinoType.VARCHAR));
    }

    @Test
    void decimalCarriesPrecisionAndScale()
    {
        // Trino-jdbc reads arguments[0] and [1] for decimal
        TrinoType decimal = TrinoType.fromJdbc(Types.DECIMAL, 12, 2, true);
        assertEquals("decimal(12,2)", decimal.displayName());
        assertEquals("decimal", decimal.column("gmv").getTypeSignature().getRawType());
        assertEquals(List.of(longArg(12), longArg(2)), arguments(decimal));
        assertEquals("18520.50", decimal.encode(new BigDecimal("18520.50")));
        // precision Trino cannot carry falls back to text
        assertEquals(TrinoType.VARCHAR, TrinoType.fromJdbc(Types.DECIMAL, 65, 2, true));
        assertEquals(List.of(), arguments(TrinoType.BIGINT));
    }

    @Test
    void mysqlDatetimeBecomesTrinoTimestampText()
    {
        // Connector/J returns LocalDateTime for DATETIME
        TrinoType datetime = TrinoType.fromJdbc(Types.TIMESTAMP, 19, 0, true);
        assertEquals("timestamp(3)", datetime.displayName());
        assertEquals(List.of(longArg(3)), arguments(datetime));
        assertEquals("2026-12-01 10:20:30.123", datetime.encode(LocalDateTime.of(2026, 12, 1, 10, 20, 30, 123_456_789)));
        assertEquals("2026-12-01 10:20:30.000", datetime.encode(Timestamp.valueOf("2026-12-01 10:20:30")));
        assertEquals("2026-12-01 00:00:00.000", datetime.encode(LocalDateTime.of(2026, 12, 1, 0, 0)));
    }

    @Test
    void fractionalSecondsKeepTheirPrecision()
    {
        TrinoType micros = TrinoType.fromJdbc(Types.TIMESTAMP, 26, 0, true);
        assertEquals("timestamp(6)", micros.displayName());
        assertEquals("2026-12-01 10:20:30.123456", micros.encode(LocalDateTime.of(2026, 12, 1, 10, 20, 30, 123_456_789)));
        assertEquals("timestamp(6)", TrinoType.fromJdbc(Types.TIMESTAMP, 0, 6, true).displayName());
    }

    @Test
    void otherTemporalValuesAreText()
    {
        assertEquals("2026-11-30", TrinoType.DATE.encode(LocalDate.of(2026, 11, 30)));
        assertEquals("2026-11-30", TrinoType.DATE.encode(java.sql.Date.valueOf("2026-11-30")));
        assertEquals("08:05:09.000", TrinoType.time(3).encode(LocalTime.of(8, 5, 9)));
        assertEquals("08:05:09.000", TrinoType.time(3).encode(java.sql.Time.valueOf("08:05:09")));
        assertEquals("2026-12-01 10:20:30.000 UTC", TrinoType.timestampWithTimeZone(3).encode(OffsetDateTime.of(2026, 12, 1, 10, 20, 30, 0, ZoneOffset.UTC)));
        assertEquals("2026-12-01 10:20:30.000 +08:00", TrinoType.timestampWithTimeZone(3).encode(OffsetDateTime.of(2026, 12, 1, 10, 20, 30, 0, ZoneOffset.ofHours(8))));
        // a temporal value in a text column is still text, never a java.time object
        assertEquals("2026-12-01 10:20:30.000", TrinoType.VARCHAR.encode(LocalDateTime.of(2026, 12, 1, 10, 20, 30)));
    }

    @Test
    void encodedValuesSerializeWithAPlainObjectMapper()
    {
        // The adapter's ObjectMapper has no java.time support, so encoded rows must never contain java.time values
        List<Object> row = Arrays.asList(
                TrinoType.fromJdbc(Types.TIMESTAMP, 19, 0, true).encode(LocalDateTime.now()),
                TrinoType.DATE.encode(LocalDate.now()),
                TrinoType.time(3).encode(LocalTime.now()),
                TrinoType.VARCHAR.encode(OffsetDateTime.now()),
                TrinoType.VARCHAR.encode(new Object()),
                TrinoType.VARBINARY.encode(new byte[] {1, 2, 3}),
                TrinoType.BIGINT.encode(null));
        assertDoesNotThrow(() -> new ObjectMapper().writeValueAsString(row));
    }

    @Test
    void numericValuesKeepTheirMeaning()
    {
        TrinoType unsignedBigint = TrinoType.fromJdbc(Types.BIGINT, 20, 0, false);
        assertEquals("decimal(20,0)", unsignedBigint.displayName());
        assertEquals("18446744073709551615", unsignedBigint.encode(new BigInteger("18446744073709551615")));
        assertEquals(TrinoType.BIGINT, TrinoType.fromJdbc(Types.INTEGER, 10, 0, false));
        assertEquals(4294967295L, TrinoType.BIGINT.encode(4294967295L));
        assertEquals(42, TrinoType.INTEGER.encode((short) 42));
        assertEquals(1.1d, TrinoType.DOUBLE.encode(1.1f));
        assertEquals(TrinoType.BOOLEAN, TrinoType.fromJdbc(Types.BIT, 1, 0, true));
        assertEquals(TrinoType.VARBINARY, TrinoType.fromJdbc(Types.BIT, 8, 0, true));
        assertEquals("AQI=", TrinoType.VARBINARY.encode(new byte[] {1, 2}));
        assertEquals(true, TrinoType.BOOLEAN.encode(1));
    }

    @Test
    void smallIntegerAndRealTypesMatchTrino()
    {
        // Spark byte, short and float columns keep their Trino types
        assertEquals("tinyint", TrinoType.TINYINT.column("b").getType());
        assertEquals("smallint", TrinoType.SMALLINT.column("s").getType());
        assertEquals("real", TrinoType.REAL.column("f").getType());
        assertEquals(List.of(), arguments(TrinoType.REAL));
        assertEquals(-128, TrinoType.TINYINT.encode((byte) -128));
        assertEquals(32_000, TrinoType.SMALLINT.encode((short) 32_000));
        assertEquals(1.5f, TrinoType.REAL.encode(1.5f));
        assertThrows(ArithmeticException.class, () -> TrinoType.TINYINT.encode(200));
        // a number in a column declared varchar is sent as text
        assertEquals("189600.75", TrinoType.VARCHAR.encode(189600.75d));
    }

    @Test
    void nestedValuesBecomeJsonText()
            throws Exception
    {
        // Spark arrays, maps and structs, and ClickHouse Array, Map and Tuple values, as JSON in a varchar column
        assertEquals("[1,2,null]", TrinoType.VARCHAR.encode(Arrays.asList(1L, 2L, null)));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("a", new BigDecimal("1.50"));
        map.put("b", List.of("x", "y"));
        assertEquals("{\"a\":1.50,\"b\":[\"x\",\"y\"]}", TrinoType.VARCHAR.encode(map));
        assertEquals("[\"2026-11-30\",\"AQI=\"]", TrinoType.VARCHAR.encode(new Object[] {LocalDate.of(2026, 11, 30), new byte[] {1, 2}}));
        assertEquals("[1,2,3]", TrinoType.VARCHAR.encode(new int[] {1, 2, 3}));
        assertEquals("[7,8]", TrinoType.VARCHAR.encode(sqlArray(new Long[] {7L, 8L})));
        assertEquals("10.0.0.1", TrinoType.VARCHAR.encode(InetAddress.getByName("10.0.0.1")));
        assertEquals("[100]", TrinoType.VARCHAR.encode(List.of(new BigDecimal("1E+2"))), "decimals are written plain");
    }

    private static java.sql.Array sqlArray(Object[] values)
    {
        return (java.sql.Array) java.lang.reflect.Proxy.newProxyInstance(TrinoTypeTest.class.getClassLoader(), new Class<?>[] {java.sql.Array.class},
                (proxy, method, args) -> "getArray".equals(method.getName()) ? values : null);
    }

    @Test
    void clickHouseJdbcTypesMapToTrinoTypes()
    {
        // what the official ClickHouse driver reports: UInt64 and Int128 as NUMERIC, Float32 as FLOAT, Array as ARRAY
        TrinoType uint64 = TrinoType.fromJdbc(Types.NUMERIC, 20, 0, false);
        assertEquals("decimal(20,0)", uint64.displayName());
        assertEquals("18446744073709551615", uint64.encode(new BigInteger("18446744073709551615")));
        assertEquals(TrinoType.VARCHAR, TrinoType.fromJdbc(Types.NUMERIC, 39, 0, true));
        assertEquals(TrinoType.DOUBLE, TrinoType.fromJdbc(Types.FLOAT, 0, 0, true));
        assertEquals(TrinoType.VARCHAR, TrinoType.fromJdbc(Types.ARRAY, 0, 0, true));
        assertEquals(TrinoType.VARCHAR, TrinoType.fromJdbc(Types.OTHER, 0, 0, true));
        assertEquals("[\"a\",\"b\"]", TrinoType.VARCHAR.encode(sqlArray(new String[] {"a", "b"})));
    }

    @Test
    void jsonSizeMatchesTheEncodedBytes()
            throws Exception
    {
        List<Object> row = Arrays.asList("abc", "中文", null, 12L, true, "a\"b", 1.5d);
        assertEquals(new ObjectMapper().writeValueAsBytes(row).length, TrinoType.jsonBytes(row));
        assertEquals(2, TrinoType.jsonBytes(List.of()));
    }

    @Test
    void blobAndClobAreCappedAndAlwaysFreed()
    {
        AtomicBoolean blobFreed = new AtomicBoolean();
        assertEquals("AQI=", TrinoType.VARBINARY.encode(fakeBlob(2L, new byte[] {1, 2}, blobFreed)));
        assertTrue(blobFreed.get());

        AtomicBoolean emptyBlobFreed = new AtomicBoolean();
        assertEquals("", TrinoType.VARBINARY.encode(fakeBlob(0L, new byte[0], emptyBlobFreed)));
        assertTrue(emptyBlobFreed.get());

        AtomicBoolean largeBlobFreed = new AtomicBoolean();
        assertThrows(IllegalStateException.class,
                () -> TrinoType.VARBINARY.encode(fakeBlob(TrinoType.MAX_LOB_BYTES + 1L, null, largeBlobFreed)));
        assertTrue(largeBlobFreed.get(), "oversized BLOB must still be freed");

        // > Integer.MAX_VALUE length must not overflow (int) length()
        AtomicBoolean hugeBlobFreed = new AtomicBoolean();
        assertThrows(IllegalStateException.class,
                () -> TrinoType.VARBINARY.encode(fakeBlob(3_000_000_000L, null, hugeBlobFreed)));
        assertTrue(hugeBlobFreed.get(), "huge BLOB must still be freed");

        AtomicBoolean clobFreed = new AtomicBoolean();
        assertEquals("hello", TrinoType.VARCHAR.encode(fakeClob(5L, "hello", clobFreed)));
        assertTrue(clobFreed.get());

        AtomicBoolean emptyClobFreed = new AtomicBoolean();
        assertEquals("", TrinoType.VARCHAR.encode(fakeClob(0L, "", emptyClobFreed)));
        assertTrue(emptyClobFreed.get());

        AtomicBoolean largeClobFreed = new AtomicBoolean();
        assertThrows(IllegalStateException.class,
                () -> TrinoType.VARCHAR.encode(fakeClob(TrinoType.MAX_CLOB_CHARS + 1L, null, largeClobFreed)));
        assertTrue(largeClobFreed.get(), "oversized CLOB must still be freed");

        AtomicBoolean hugeClobFreed = new AtomicBoolean();
        assertThrows(IllegalStateException.class,
                () -> TrinoType.VARCHAR.encode(fakeClob(3_000_000_000L, null, hugeClobFreed)));
        assertTrue(hugeClobFreed.get(), "huge CLOB must still be freed");
    }

    private static Blob fakeBlob(long length, byte[] data, AtomicBoolean freed)
    {
        return (Blob) java.lang.reflect.Proxy.newProxyInstance(TrinoTypeTest.class.getClassLoader(), new Class<?>[] {Blob.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "length" -> length;
                    case "getBytes" -> data;
                    case "free" -> {
                        freed.set(true);
                        yield null;
                    }
                    default -> null;
                });
    }

    private static Clob fakeClob(long length, String data, AtomicBoolean freed)
    {
        return (Clob) java.lang.reflect.Proxy.newProxyInstance(TrinoTypeTest.class.getClassLoader(), new Class<?>[] {Clob.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "length" -> length;
                    case "getSubString" -> data;
                    case "free" -> {
                        freed.set(true);
                        yield null;
                    }
                    default -> null;
                });
    }
}
