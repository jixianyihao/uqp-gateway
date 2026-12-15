package io.uqp.workspace.domain.analytics;

import io.trino.sql.parser.SqlParser;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The native receipt verifier and the Java planner must agree on the exact aggregate. */
class GenieNativeContractTest
{
    @Test
    void nativeMetricsAreReproducibleWithAllThreeSourcesBound() throws Exception
    {
        var planner = new GenieQueryPlanner(Map.of("tables", List.of(
                "datalake.terminal_ops.device_activation", "datalake.terminal_ops.app_weekly",
                "datalake.terminal_ops.fold_fingerprint")));
        try (var input = getClass().getResourceAsStream("/contracts/terminal-ops.json")) {
            var fixtures = WorkspaceJson.MAPPER.readTree(Objects.requireNonNull(input));
            assertEquals(3, fixtures.size());
            for (var test : fixtures) {
                String question = test.get("question").textValue();
                var plan = planner.plan(question, null, false);
                assertEquals("", plan.clarification(), question);
                var expected = test.get("analysis");
                assertEquals(expected.get("context"), WorkspaceJson.MAPPER.valueToTree(plan.analysis().get("context")), question);
                assertEquals(expected.get("valueColumn").textValue(), plan.valueColumn(), question);
                assertEquals(test.get("sql").textValue(), plan.sql().replaceAll("\\s+", " "), question);
                new SqlParser().createStatement(plan.sql());
            }
        }
    }
}
