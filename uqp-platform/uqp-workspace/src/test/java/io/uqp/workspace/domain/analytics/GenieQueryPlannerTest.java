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
    private static final GenieQueryPlanner.Source SOURCE =
            new GenieQueryPlanner.Source("datalake", "terminal_ops", "fold_fingerprint");
    private final GenieQueryPlanner planner = new GenieQueryPlanner(Map.of("tables", List.of(SOURCE.name())));
    private static final String APPS = "datalake.terminal_ops.app_weekly";
    private static final String ACTIVATIONS = "datalake.terminal_ops.device_activation";
    private final GenieQueryPlanner devices = new GenieQueryPlanner(
            Map.of("tables", List.of(SOURCE.name(), APPS, ACTIVATIONS)), LocalDate.of(2026, 12, 20));

    @Test
    void modelSqlMustReadOnlyTheSelectedTableIncludingNestedReferences()
    {
        String source = SOURCE.name();
        assertTrue(GenieQueryPlanner.safeModelSql("SELECT model, SUM(attempts) FROM " + source + " GROUP BY model", SOURCE));
        assertTrue(GenieQueryPlanner.safeModelSql("SELECT COUNT(*) FROM " + source, SOURCE));
        for (String sql : List.of(
                "SELECT * FROM " + source,
                "SELECT f.* FROM " + source + " f",
                "SELECT 1",
                "SELECT model FROM fold_fingerprint",
                "SELECT model FROM terminal_ops.fold_fingerprint",
                "SELECT model FROM archive.terminal_ops.fold_fingerprint",
                "SELECT model FROM datalake.other.fold_fingerprint",
                "SELECT model FROM " + source + " JOIN datalake.terminal_ops.events USING (model)",
                "SELECT model FROM " + source + " WHERE model IN (SELECT model FROM events)",
                "WITH extra AS (SELECT model FROM events) SELECT model FROM " + source,
                "SELECT model FROM " + source + " UNION ALL SELECT model FROM events",
                "SELECT model FROM TABLE(system.query(query => 'SELECT model FROM events'))",
                "SELECT model FROM " + source + " WHERE dt = ?",
                "SELECT model FROM " + source + "; SELECT model FROM events",
                "DELETE FROM " + source)) {
            assertFalse(GenieQueryPlanner.safeModelSql(sql, SOURCE), sql);
        }
    }

    @Test
    void rateRequiresActualDateAndNumericFieldsOnTheChosenTable()
    {
        var plan = planner.plan("昨天指纹解锁率是多少？", null, false);
        assertTrue(plan.clarification().isEmpty());
        assertTrue(plan.sql().contains("GROUP BY model"));
        assertTrue(plan.supportedBy(Map.of("dt", "date", "model", "varchar", "successes", "bigint", "attempts", "bigint")));
        assertFalse(plan.supportedBy(Map.of("dt", "date", "model", "varchar", "successes", "bigint")));
        assertFalse(plan.supportedBy(Map.of("dt", "date", "model", "varchar", "successes", "varchar", "attempts", "bigint")));
        assertFalse(plan.supportedBy(Map.of("dt", "varchar", "model", "varchar", "successes", "bigint", "attempts", "bigint")));
    }

    @Test
    void aDifferentMetricCannotReuseAValidRateOrFallBackToRows()
    {
        var first = planner.plan("昨天各机型的指纹解锁成功率是多少？", null, false);
        var previous = WorkspaceJson.MAPPER.valueToTree(first.analysis().get("context"));
        for (String question : List.of("异常设备占比是多少？", "昨天指纹解锁成功率同比是多少？", "APR 稳定性呢？",
                "昨天 Find N5 指纹解锁率", "上个月指纹率")) {
            var next = planner.plan(question, previous, false);
            assertFalse(next.clarification().isEmpty(), question);
            assertFalse(next.usesModel());
            assertThrows(IllegalStateException.class, next::sql);
        }
    }

    @Test
    void previousWeekIsTheLastCompletedMondayThroughSundayEvenOnSunday()
    {
        for (String question : List.of("上周 OPPO 最新上市产品的激活量，按机型统计", "上周 Top 5 应用有哪些？",
                "上周 APR 稳定性如何？按版本统计", "上周折叠屏指纹解锁率，按机型和版本统计")) {
            var result = devices.plan(question, null, true);
            assertTrue(result.clarification().isEmpty(), question);
            assertFalse(result.usesModel());
            assertEquals("2026-12-07", context(result).path("from").asText());
            assertEquals("2026-12-13", context(result).path("to").asText());
            assertTrue(GenieQueryPlanner.safeModelSql(result.sql(), result.source()), result::sql);
        }
        var all = devices.plan("昨天最新产品的激活量", null, false);
        assertFalse(context(all).has("brand"));
        assertEquals("""
                SELECT model, COUNT(DISTINCT device_key) AS activated
                FROM datalake.terminal_ops.device_activation
                WHERE launch_date = (SELECT MAX(launch_date) FROM datalake.terminal_ops.device_activation) AND dt BETWEEN DATE '2026-12-19' AND DATE '2026-12-19'
                GROUP BY model
                ORDER BY activated DESC, model LIMIT 100
                """.strip(), all.sql());
    }

    @Test
    void missingDateClarificationsCanBeConfirmedWithoutRelyingOnPreviousSql()
    {
        for (String question : List.of("OPPO 最新产品的激活量", "TOP 应用使用情况", "APR 稳定性")) {
            var first = devices.plan(question, null, false);
            assertFalse(first.clarification().isEmpty());
            assertFalse(first.usesModel());
            assertThrows(IllegalStateException.class, first::sql);
            assertEquals(2, first.choices().size());
            assertEquals(APPS.equals(first.source().name()) ? "上周" : "昨天", first.choices().getFirst().get("label"));
            for (var choice : first.choices()) {
                var confirmed = devices.plan(choice.get("question"), null, false);
                assertTrue(confirmed.clarification().isEmpty(), choice::toString);
                for (String key : List.of("metric", "table", "brand", "groupBy")) {
                    assertEquals(context(first).path(key), context(confirmed).path(key));
                }
            }
        }
    }

    @Test
    void datesCanBeReplacedOrExplicitlyCarriedAcrossMetricsWithoutReusingOldDimensions()
    {
        var activation = devices.plan("近 7 天 OPPO 最新产品的激活量", null, false);
        assertEquals("2026-12-13", context(activation).path("from").asText());
        var changed = devices.plan("改成2026-12-13", context(activation), false);
        assertEquals("oppo", context(changed).get("brand").asText());
        assertTrue(changed.sql().contains("WHERE LOWER(model) LIKE 'oppo %') AND LOWER(model) LIKE 'oppo %'"));
        var needsDate = devices.plan("TOP 应用使用情况", context(changed), true);
        assertFalse(needsDate.clarification().isEmpty());
        assertFalse(context(needsDate).has("brand"));
        assertFalse(context(needsDate).has("from"));
        var top = devices.plan("上周呢？", context(needsDate), true);
        assertTrue(top.sql().endsWith("GROUP BY app\nORDER BY active DESC, app LIMIT 5"));
        var apr = devices.plan("同一时间段的 APR 呢？", context(top), true);
        assertEquals("affected_pct", apr.valueColumn());
        assertTrue(apr.sql().contains("week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'"));
        assertTrue(apr.sql().endsWith("GROUP BY os_build\nORDER BY os_build LIMIT 100"));
        var drill = devices.plan("再按应用呢？", context(apr), false);
        assertTrue(drill.sql().endsWith("GROUP BY os_build, app\nORDER BY os_build, app LIMIT 100"));
        var overall = devices.plan("整体呢？", context(drill), false);
        assertFalse(overall.sql().contains("GROUP BY"));
        assertFalse(devices.plan("近7天呢？", context(overall), false).sql().contains("GROUP BY"));
        var count = devices.plan("上周 app_weekly 行数", null, false);
        assertTrue(count.sql().contains("WHERE week_end BETWEEN"));
    }

    @Test
    void ambiguityUnsupportedFiltersAndUnknownRankingNeverFallBackToTheModel()
    {
        for (String question : List.of("上周 TOP 10 应用", "上周前六名应用", "上周 Top 50 应用", "上周按使用时长排名前五的应用",
                "上周 APR 和 Top 5 应用", "上周相机 APR", "上周 指纹率和激活量", "昨天 OPPO Find X10 激活量",
                "上周激活量按版本", "上周按天看 APR", "昨天和上周 APR", "2026-12-12和2026-12-19 APR", "从2026-12-12至 APR",
                "上周 APR 同比", "昨天 app_weekly 激活量", "上周 device_activation APR", "昨天按机型看 Top 应用")) {
            var result = devices.plan(question, null, true);
            assertFalse(result.clarification().isEmpty(), question);
            assertFalse(result.usesModel(), question);
            assertThrows(IllegalStateException.class, result::sql, question);
        }
        var ambiguous = new GenieQueryPlanner(Map.of("tables", List.of(APPS, "archive.terminal_ops.app_weekly")));
        assertFalse(ambiguous.plan("上周 APR", null, false).clarification().isEmpty());
        assertEquals(APPS, ambiguous.plan("上周 " + APPS + " APR", null, false).source().name());
        assertThrows(WorkspaceApiException.class, () -> devices.plan("昨天 archive.other.device_activation 激活量", null, false));
        for (var bad : List.of(Map.of("metric", "apr", "brand", "oppo"), Map.of("metric", "activations", "brand", "unknown"),
                Map.of("metric", "activations", "table", APPS), Map.of("metric", "top_apps", "table", APPS, "groupBy", List.of("model")))) {
            assertThrows(WorkspaceApiException.class, () -> devices.plan("上周呢？", WorkspaceJson.MAPPER.valueToTree(bad), false));
        }
    }

    @Test
    void currentTableMustStillHaveTheRequiredDateAndMetricColumns()
    {
        var activation = devices.plan("昨日激活量", null, false);
        var top = devices.plan("上周 TOP 应用使用情况", null, false);
        var apr = devices.plan("上周 APR", null, false);
        assertTrue(activation.supportedBy(Map.of("model", "string", "device_key", "varchar", "launch_date", "date", "dt", "date")));
        assertFalse(activation.supportedBy(Map.of("model", "string", "device_key", "varchar", "dt", "date")));
        assertTrue(top.supportedBy(Map.of("app", "string", "device_key", "string", "week_end", "date")));
        assertFalse(top.supportedBy(Map.of("app", "string", "device_key", "string", "dt", "date")));
        assertTrue(apr.supportedBy(Map.of("os_build", "string", "device_key", "string", "week_end", "date", "crashes", "int", "anrs", "bigint")));
        assertFalse(apr.supportedBy(Map.of("os_build", "string", "device_key", "string", "week_end", "date", "crashes", "int", "anrs", "string")));
    }

    private static JsonNode context(GenieQueryPlanner.Plan plan)
    {
        return WorkspaceJson.MAPPER.valueToTree(plan.analysis().get("context"));
    }

    @Test
    void configuredModelStillNeedsADefinedRateAndStartsOpenQuestionsWithoutStaleFilters()
    {
        var first = planner.plan("昨天各机型的指纹解锁成功率是多少？", null, true);
        assertFalse(first.usesModel());
        var previous = WorkspaceJson.MAPPER.valueToTree(first.analysis().get("context"));
        var unclear = planner.plan("异常设备占比是多少？", previous, true);
        assertFalse(unclear.clarification().isEmpty());
        assertFalse(unclear.usesModel());
        var open = planner.plan("统计金额中位数", previous, true);
        assertTrue(open.usesModel());
        var context = WorkspaceJson.MAPPER.valueToTree(open.analysis().get("context"));
        for (String key : List.of("metric", "from", "to", "groupBy")) {
            assertFalse(context.hasNonNull(key), key);
        }
    }
}
