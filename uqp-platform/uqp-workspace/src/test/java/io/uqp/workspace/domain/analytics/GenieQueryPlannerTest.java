package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenieQueryPlannerTest
{
    private static final GenieQueryPlanner.Source ORDERS =
            new GenieQueryPlanner.Source("lakehouse", "sales", "orders");
    private static final String REVENUE = "lakehouse.sales.daily_revenue";
    private final GenieQueryPlanner single = new GenieQueryPlanner(
            Map.of("tables", List.of(ORDERS.name())), LocalDate.of(2026, 12, 20));
    private final GenieQueryPlanner multi = new GenieQueryPlanner(
            Map.of("tables", List.of(ORDERS.name(), REVENUE)), LocalDate.of(2026, 12, 20));

    @Test
    void modelSqlMustReadOnlyTheSelectedTableIncludingNestedReferences()
    {
        String source = ORDERS.name();
        assertTrue(GenieQueryPlanner.safeModelSql("SELECT region, SUM(amount) FROM " + source + " GROUP BY region", ORDERS));
        assertTrue(GenieQueryPlanner.safeModelSql("SELECT COUNT(*) FROM " + source, ORDERS));
        for (String sql : List.of(
                "SELECT * FROM " + source,
                "SELECT o.* FROM " + source + " o",
                "SELECT 1",
                "SELECT region FROM orders",
                "SELECT region FROM sales.orders",
                "SELECT region FROM archive.sales.orders",
                "SELECT region FROM lakehouse.other.orders",
                "SELECT region FROM " + source + " JOIN lakehouse.sales.events USING (region)",
                "SELECT region FROM " + source + " WHERE region IN (SELECT region FROM events)",
                "WITH extra AS (SELECT region FROM events) SELECT region FROM " + source,
                "SELECT region FROM " + source + " UNION ALL SELECT region FROM events",
                "SELECT region FROM TABLE(system.query(query => 'SELECT region FROM events'))",
                "SELECT region FROM " + source + " WHERE dt = ?",
                "SELECT region FROM " + source + "; SELECT region FROM events",
                "DELETE FROM " + source)) {
            assertFalse(GenieQueryPlanner.safeModelSql(sql, ORDERS), sql);
        }
    }

    @Test
    void genericCountSupportsArbitraryValidatedColumnsAndDateColumns()
    {
        var plan = single.plan("昨天按 region 和 channel 统计总行数", null, false);
        assertTrue(plan.clarification().isEmpty());
        assertFalse(plan.usesModel());
        assertEquals("""
                SELECT region, channel, COUNT(*) AS total_rows
                FROM lakehouse.sales.orders
                WHERE dt BETWEEN DATE '2026-12-19' AND DATE '2026-12-19'
                GROUP BY region, channel
                ORDER BY total_rows DESC, region, channel LIMIT 100
                """.strip(), plan.sql());
        assertTrue(plan.supportedBy(Map.of("dt", "date", "region", "varchar", "channel", "varchar")));
        assertTrue(plan.supportedBy(Map.of("dt", "timestamp(3)", "region", "varchar", "channel", "varchar")));
        assertFalse(plan.supportedBy(Map.of("dt", "date", "region", "varchar")));
        assertFalse(plan.supportedBy(Map.of("dt", "varchar", "region", "varchar", "channel", "varchar")));

        var customDate = single.plan("改成2026-12-13", WorkspaceJson.MAPPER.valueToTree(Map.of(
                "table", ORDERS.name(), "metric", "count", "dateColumn", "order_date",
                "from", "2026-12-07", "to", "2026-12-13", "groupBy", List.of("region"))), false);
        assertTrue(customDate.sql().contains("WHERE order_date BETWEEN DATE '2026-12-13' AND DATE '2026-12-13'"));
        assertTrue(customDate.supportedBy(Map.of("order_date", "date", "region", "varchar")));
        assertFalse(customDate.supportedBy(Map.of("dt", "date", "region", "varchar")));
    }

    @Test
    void previousWeekAndFollowUpsUpdateDatesAndGroupsCleanly()
    {
        var first = multi.plan("上周按 region 统计 orders 总行数", null, true);
        assertTrue(first.clarification().isEmpty());
        assertFalse(first.usesModel());
        assertEquals("2026-12-07", context(first).path("from").asText());
        assertEquals("2026-12-13", context(first).path("to").asText());
        assertTrue(GenieQueryPlanner.safeModelSql(first.sql(), first.source()), first::sql);

        var drill = multi.plan("再按 channel 呢？", context(first), false);
        assertTrue(drill.sql().endsWith("GROUP BY region, channel\nORDER BY total_rows DESC, region, channel LIMIT 100"));

        var changed = multi.plan("改成2026-12-13", context(drill), false);
        assertEquals("2026-12-13", context(changed).path("from").asText());
        assertEquals("2026-12-13", context(changed).path("to").asText());

        var overall = multi.plan("整体呢？", context(changed), false);
        assertFalse(overall.sql().contains("GROUP BY"));
        assertFalse(multi.plan("近7天呢？", context(overall), false).sql().contains("GROUP BY"));
    }

    @Test
    void ambiguityAndInvalidContextNeverSilentlyWidenQueries()
    {
        for (String question : List.of("上周总行数同比", "昨天和上周总行数", "2026-12-12和2026-12-19 总行数",
                "从2026-12-12至 总行数", "昨天按 region 统计整体总行数", "按 region, channel, city, tier, dept 统计总行数")) {
            var result = single.plan(question, null, true);
            assertFalse(result.clarification().isEmpty(), question);
            assertFalse(result.usesModel(), question);
            assertThrows(IllegalStateException.class, result::sql, question);
        }
        assertFalse(multi.plan("统计总行数", null, false).clarification().isEmpty());
        assertEquals(REVENUE, multi.plan("统计 " + REVENUE + " 总行数", null, false).source().name());
        assertThrows(WorkspaceApiException.class, () -> multi.plan("统计 archive.other.orders 总行数", null, false));
        for (var bad : List.of(
                Map.of("metric", "unknown"),
                Map.of("metric", "count", "brand", "custom"),
                Map.of("metric", "count", "dateColumn", "dt; DROP TABLE x"),
                Map.of("metric", "count", "table", ORDERS.name(), "groupBy", List.of("region, secret")))) {
            assertThrows(WorkspaceApiException.class, () -> single.plan("上周呢？", WorkspaceJson.MAPPER.valueToTree(bad), false));
        }
    }

    @Test
    void configuredModelHandlesOpenQuestionsWithoutStaleFilters()
    {
        var first = single.plan("昨天按 region 统计总行数", null, true);
        assertFalse(first.usesModel());
        var previous = context(first);
        var unclear = single.plan("随便看看", previous, true);
        assertFalse(unclear.clarification().isEmpty());
        assertFalse(unclear.usesModel());

        var open = single.plan("统计金额中位数", previous, true);
        assertTrue(open.usesModel());
        var ctx = context(open);
        for (String key : List.of("metric", "from", "to", "groupBy", "dateColumn")) {
            assertFalse(ctx.hasNonNull(key), key);
        }
    }

    private static JsonNode context(GenieQueryPlanner.Plan plan)
    {
        return WorkspaceJson.MAPPER.valueToTree(plan.analysis().get("context"));
    }
}
