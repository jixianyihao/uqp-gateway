package io.uqp.workspace.domain.analytics;

import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenieQueryPlannerTest
{
    private static final GenieQueryPlanner.Source SOURCE =
            new GenieQueryPlanner.Source("datalake", "terminal_ops", "fold_fingerprint");
    private final GenieQueryPlanner planner = new GenieQueryPlanner(Map.of("tables", List.of(SOURCE.name())));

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
                "昨天 Find N5 指纹解锁率", "上周指纹率")) {
            var next = planner.plan(question, previous, false);
            assertFalse(next.clarification().isEmpty(), question);
            assertFalse(next.usesModel());
            assertThrows(IllegalStateException.class, next::sql);
        }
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
