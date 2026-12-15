package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.support.PrepSqlCompiler.Purpose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrepQualityTest
{
    private static ObjectNode rule(String key, String action)
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("type", "QUALITY").put("ruleKey", key)
                .put("action", action).put("column", "successes").put("op", "<=").put("otherColumn", "attempts");
    }

    private static ObjectNode flow(ObjectNode... steps)
    {
        var body = WorkspaceJson.MAPPER.createObjectNode().put("sourceEngine", "TRINO").put("sourceTable", "quality_input");
        body.putArray("steps").addAll(List.of(steps));
        return body;
    }

    @Test
    void checksUseEachRulesInputBeforeDropAggregationOrOuterLimit()
    {
        var present = rule("present", "KEEP").put("op", "NOT_NULL");
        present.remove("otherColumn");
        var aggregate = WorkspaceJson.MAPPER.createObjectNode().put("type", "AGGREGATE");
        var nonempty = rule("nonempty", "FAIL").put("op", ">").put("column", "row_count").put("value", "0");
        nonempty.remove("otherColumn");
        var flow = flow(present, rule("counts", "DROP"), aggregate, nonempty);
        var job = PrepSqlCompiler.plan(flow, Purpose.JOB);
        var checks = job.qualityChecks();
        assertEquals(List.of("present", "counts", "nonempty"), checks.stream().map(c -> c.get("ruleKey")).toList());
        assertEquals(List.of("KEEP", "DROP", "FAIL"), checks.stream().map(c -> c.get("action")).toList());
        assertEquals(checks, PrepSqlCompiler.qualityChecks(flow));
        for (Map<String, Object> check : checks) {
            String sql = check.get("sql").toString();
            assertTrue(SqlSafetyGuard.isReadOnlySql(sql), sql);
            assertTrue(sql.contains("COUNT(*) AS checked_rows"));
            assertTrue(sql.contains("THEN NULL ELSE 1 END) AS failed_rows"));
            assertFalse(sql.contains("LIMIT"));
        }
        assertTrue(checks.get(0).get("sql").toString().contains("(successes IS NOT NULL)"));
        assertFalse(checks.get(1).get("sql").toString().contains("WHERE"));
        String last = checks.get(2).get("sql").toString();
        assertTrue(last.contains("WHERE successes <= attempts"));
        assertTrue(last.indexOf("WHERE successes <= attempts") < last.indexOf("COUNT(*) AS row_count"));
        assertTrue(last.contains("FROM step_2\nHAVING CAST(CASE WHEN COUNT("));
        assertFalse(job.sql().contains("successes IS NOT NULL"));
        assertTrue(job.sql().contains("UQP_QUALITY_nonempty_"));
        assertEquals(job.sql() + "\nLIMIT 200", PrepSqlCompiler.compile(flow, Purpose.PREVIEW));
    }

    @Test
    void priorLimitsBelongToTheInputAndLaterLimitsCannotShrinkTheCheck()
    {
        var limit = WorkspaceJson.MAPPER.createObjectNode().put("type", "LIMIT").put("limit", 300);
        var body = flow(rule("all_rows", "FAIL"), limit, rule("first_300", "FAIL"));
        for (String engine : List.of("TRINO", "SPARK")) {
            body.put("sourceEngine", engine);
            var plan = PrepSqlCompiler.plan(body, Purpose.JOB);
            String first = plan.qualityChecks().getFirst().get("sql").toString();
            String second = plan.qualityChecks().getLast().get("sql").toString();
            assertFalse(first.contains("LIMIT"));
            assertTrue(second.contains("LIMIT 300"));
            for (String sql : List.of(first, second, plan.sql())) {
                assertTrue(sql.contains(engine.equals("SPARK") ? "raise_error(" : "HAVING CAST(CASE WHEN"));
                assertTrue(SqlSafetyGuard.isReadOnlySql(sql));
            }
            assertTrue(plan.sql().contains("UQP_QUALITY_all_rows_"));
            assertTrue(plan.sql().contains("UQP_QUALITY_first_300_"));
        }
        var legacy = flow(limit);
        assertEquals(List.of(), PrepSqlCompiler.qualityChecks(legacy));
        assertEquals("WITH step_1 AS (\n  SELECT *\n  FROM quality_input\n  LIMIT 300\n)\nSELECT *\nFROM step_1",
                PrepSqlCompiler.compile(legacy, Purpose.JOB));
    }

    @Test
    void rejectsUnknownFieldsUnsafeOperandsDuplicateNamesAndOversizedRuleSets()
    {
        var valid = rule("valid", "KEEP").put("id", "step-1");
        var noRight = valid.deepCopy();
        noRight.remove("otherColumn");
        for (var step : List.of(valid.deepCopy().put("sql", "SELECT 1"), valid.deepCopy().put("ruleKey", "x' OR true"),
                valid.deepCopy().put("ruleKey", "x".repeat(41)), valid.deepCopy().put("action", "IGNORE"),
                valid.deepCopy().put("op", "= 0 OR 1="), valid.deepCopy().put("op", "NOT_NULL"),
                valid.deepCopy().put("column", "null"), valid.deepCopy().put("column", "current_date"),
                valid.deepCopy().put("otherColumn", "a.b"), valid.deepCopy().put("otherColumn", "b--"),
                valid.deepCopy().put("value", "0"), noRight, noRight.deepCopy().put("value", 1),
                noRight.deepCopy().put("value", "0 OR TRUE"), noRight.deepCopy().put("value", "1e10"),
                noRight.deepCopy().put("value", "0".repeat(39)))) {
            assertThrows(WorkspaceApiException.class, () -> PrepSqlCompiler.compile(flow(step), Purpose.JOB), step::toString);
        }
        assertThrows(WorkspaceApiException.class, () -> PrepSqlCompiler.validateQuality(flow(valid, rule("VALID", "DROP")).path("steps")));
        var many = flow();
        var steps = many.withArray("steps");
        for (int i = 0; i < 8; i++) steps.add(rule("check_" + i, "KEEP"));
        assertEquals(8, PrepSqlCompiler.qualityChecks(many).size());
        steps.add(valid);
        assertThrows(WorkspaceApiException.class, () -> PrepSqlCompiler.qualityChecks(many));
        for (String number : List.of("-1.5", "0", "9".repeat(38))) {
            assertEquals(1, PrepSqlCompiler.qualityChecks(flow(noRight.deepCopy().put("value", number))).size());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    void fullInputGateReallyRaisesWhenOnlyRow201IsInvalidEvenForCountOnlyConsumers() throws SQLException
    {
        // Exercise the portable Trino CASE/CAST SQL on an isolated, read-only generated input.
        var body = flow(rule("valid_counts", "FAIL"));
        var job = PrepSqlCompiler.plan(body, Purpose.JOB);
        String check = job.qualityChecks().getFirst().get("sql").toString();
        String preview = PrepSqlCompiler.compile(body, Purpose.PREVIEW);
        String good = "WITH quality_input AS (SELECT i AS attempts, i AS successes FROM generate_series(1,201) AS sample_data(i)) ";
        String bad = good.replace("i AS successes", "NULLIF(i, 201) AS successes");
        var env = System.getenv();
        try (var db = DriverManager.getConnection(env.get("UQP_WORKSPACE_TEST_PG_URL"),
                env.getOrDefault("UQP_WORKSPACE_TEST_PG_USER", env.getOrDefault("UQP_TEST_PG_USER", "postgres")),
                env.getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", env.getOrDefault("UQP_TEST_PG_PASSWORD", "")));
                var statement = db.createStatement()) {
            try (var rs = statement.executeQuery(good + check)) {
                assertTrue(rs.next());
                assertEquals(201L, rs.getLong("checked_rows"));
                assertEquals(0L, rs.getLong("failed_rows"));
            }
            for (String sql : List.of(check, preview, job.sql(), "SELECT COUNT(*) FROM (" + check + ") AS check_count",
                    "SELECT COUNT(*) FROM (" + job.sql() + ") AS job_count")) {
                SQLException error = assertThrows(SQLException.class, () -> statement.executeQuery(bad + sql), sql);
                assertEquals("22P02", error.getSQLState(), error::getMessage);
                assertTrue(error.getMessage().contains("UQP_QUALITY_valid_counts_1"), error::getMessage);
            }
        }
    }
}
