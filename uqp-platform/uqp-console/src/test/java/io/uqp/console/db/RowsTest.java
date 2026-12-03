package io.uqp.console.db;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowsTest
{
    @Test
    void columnNamesBecomeCamelCase()
    {
        assertEquals("accountCpu1dSec", Rows.camel("account_cpu_1d_sec"));
        assertEquals("maxConcurrencyPerAccount", Rows.camel("max_concurrency_per_account"));
        assertEquals("isDefault", Rows.camel("is_default"));
        assertEquals("spark7dSec", Rows.camel("spark_7d_sec"));
        assertEquals("cid", Rows.camel("cid"));
        assertEquals("x", Rows.camel("_x"));
    }

    @Test
    void rowsBecomeApiObjects()
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("group_slug", "dbsg1");
        row.put("updated_at", LocalDateTime.of(2026, 12, 1, 16, 33, 19, 766_000_000));
        row.put("ciphertext", new byte[] {1, 2, 3});
        row.put("port", 8080);
        row.put("spark_pool", null);
        Map<String, Object> out = Rows.camelize(row);
        assertEquals(List.of("groupSlug", "updatedAt", "port", "sparkPool"), List.copyOf(out.keySet()));
        assertEquals(Instant.parse("2026-12-01T16:33:19.766Z"), out.get("updatedAt"));
        assertNull(out.get("sparkPool"));
        assertTrue(out.containsKey("sparkPool"));
    }

    @Test
    void dateTimesAreUtcInstantsWrittenWithZ()
    {
        LocalDateTime stored = LocalDateTime.of(2026, 12, 1, 8, 0);
        assertEquals(Instant.parse("2026-12-01T08:00:00Z"), Rows.value(stored));
        assertEquals(Instant.parse("2026-12-01T08:00:00Z"), Rows.value(java.sql.Timestamp.valueOf(stored)));
        assertEquals(Instant.parse("2026-12-01T08:00:00Z"), Rows.instant(stored));
        assertNull(Rows.instant(null));
        assertNull(Rows.instant("2026-12-01"));
        assertEquals("{\"at\":\"2026-12-01T08:00:00.120Z\"}",
                Json.write(Map.of("at", Rows.value(LocalDateTime.of(2026, 12, 1, 8, 0, 0, 120_000_000)))));
    }

    @Test
    void jsonListColumnsAreReadLikeTheGatewayReadsThem()
    {
        assertEquals(List.of(), Rows.stringList(null));
        assertEquals(List.of(), Rows.stringList(" "));
        assertEquals(List.of(), Rows.stringList("not json"));
        assertEquals(List.of(), Rows.stringList("{\"a\":1}"));
        assertEquals(List.of(), Rows.stringList("\"alice\""));
        assertEquals(List.of("alice", "bob"), Rows.stringList("[\"alice\",\"bob\"]"));
        assertEquals(List.of("1", "2"), Rows.stringList("[1, 2]"));
        assertEquals(List.of("a"), Rows.stringList("[\"a\", null]"));
    }

    @Test
    void jsonArrayColumnsBecomeRealArrays()
    {
        JsonNode catalogs = Rows.jsonArray("[{\"name\":\"tpch\",\"permissionName\":\"tpch\"}]");
        assertTrue(catalogs.isArray());
        assertEquals("tpch", catalogs.get(0).get("permissionName").asText());
        assertEquals(0, Rows.jsonArray("{}").size());
        assertEquals(0, Rows.jsonArray("[broken").size());
        assertEquals(0, Rows.jsonArray(null).size());
        assertEquals("[\"D0\",\"D_DATA\"]", Rows.toJsonText(List.of("D0", "D_DATA")));
    }

    @Test
    void scalarHelpers()
    {
        assertTrue(Rows.bool(1));
        assertFalse(Rows.bool(0));
        assertTrue(Rows.bool(Boolean.TRUE));
        assertTrue(Rows.bool("1"));
        assertFalse(Rows.bool(null));
        assertEquals(5, Rows.intOrNull(5L));
        assertNull(Rows.intOrNull("5"));
        assertEquals(7, Rows.intOr(null, 7));
        assertEquals(9L, Rows.longOrNull(9));
        assertNull(Rows.text("  "));
        assertEquals("adhoc", Rows.text(" adhoc "));
    }

    @Test
    void strictListsReadLikeTheGatewayConfigLoader()
    {
        assertEquals(java.util.Optional.of(List.of()), Rows.strictStringList(null, java.util.function.UnaryOperator.identity()));
        assertEquals(java.util.Optional.of(List.of()), Rows.strictStringList("  ", java.util.function.UnaryOperator.identity()));
        assertEquals(java.util.Optional.of(List.of()), Rows.strictStringList("[]", java.util.function.UnaryOperator.identity()));
        assertEquals(java.util.Optional.of(List.of("A", "B")), Rows.strictStringList("[\" a \", null, \"\", \"b\"]", String::toUpperCase));
        assertEquals(java.util.Optional.of(List.of("1")), Rows.strictStringList("[1]", java.util.function.UnaryOperator.identity()));
        assertTrue(Rows.strictStringList("not json", java.util.function.UnaryOperator.identity()).isEmpty());
        assertTrue(Rows.strictStringList("\"x\"", java.util.function.UnaryOperator.identity()).isEmpty());
        assertTrue(Rows.strictStringList("[\"\", null]", java.util.function.UnaryOperator.identity()).isEmpty(), "only blanks is unreadable");
    }
}
