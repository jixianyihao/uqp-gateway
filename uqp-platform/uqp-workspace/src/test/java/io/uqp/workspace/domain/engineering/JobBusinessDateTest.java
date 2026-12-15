package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.node.ArrayNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JobBusinessDateTest
{
    private static final String DATE = "DATE '${business_date}'";
    private static final String FIELD = "businessDateOffsetDays";

    @Test
    void onlyExplicitJobsBindAllDatesAndPreserveOriginalTemplateInReview()
    {
        String sql = "  SELECT date\n'${business_date}', " + DATE + ", 'it''s okay' /* note */\n";
        var tasks = job(sql, -31);
        tasks.addObject().put("sql", "SELECT 1").put(FIELD, -31);
        assertEquals(-31, JobBusinessDate.offset(tasks));
        var resolved = JobTaskPreflight.resolveTask(tasks.get(0), 1, id -> null);
        String expected = "  SELECT date\n'2024-02-29', DATE '2024-02-29', 'it''s okay' /* note */\n";
        assertEquals(expected, JobBusinessDate.bind(sql, LocalDate.of(2024, 2, 29)));
        assertEquals(sql, resolved.get("sql"));
        assertEquals(-31, resolved.get(FIELD));
        assertEquals(sql, tasks.get(0).get("sql").textValue());
        assertEquals(0, JobBusinessDate.offset(job("SELECT DaTe\t'${business_date}'", 0)));

        var legacy = WorkspaceJson.MAPPER.createArrayNode();
        legacy.addObject().put("sql", "  SELECT " + DATE + "  ");
        assertNull(JobBusinessDate.offset(legacy));
        var old = JobTaskPreflight.resolveTask(legacy.get(0), 1, id -> null);
        assertFalse(old.containsKey(FIELD));
        assertEquals("SELECT " + DATE, old.get("sql"));
    }

    @Test
    void rejectsMissingInvalidOrConflictingOffsetsAndSavedQueriesBeforeAnyLookup()
    {
        for (Object value : List.of(-32, 1, 4294967295L, -1.0, "-1", true, List.of())) {
            var tasks = job("SELECT " + DATE, -1);
            tasks.addObject().put("sql", "SELECT 1").set(FIELD, WorkspaceJson.MAPPER.valueToTree(value));
            assertNull(JobBusinessDate.readOffset(tasks.get(1)));
            rejected(tasks);
        }
        var mixed = job("SELECT " + DATE, 0);
        var other = mixed.addObject().put("sql", "SELECT 1");
        rejected(mixed);
        other.putNull(FIELD);
        rejected(mixed);
        other.put(FIELD, -1);
        rejected(mixed);
        other.put(FIELD, 0).put("queryId", "private");
        var preflight = new JobTaskPreflight(null, null, null, null, null, "");
        var error = assertThrows(WorkspaceApiException.class,
                () -> preflight.check(null, "", Map.of("tasks", mixed), false));
        assertEquals("INVALID_BUSINESS_DATE", error.code());
        rejected(job("SELECT 1", -1));
        var dynamicSchema = job("SELECT " + DATE, -1);
        dynamicSchema.addObject().put("sql", "SELECT 1").put(FIELD, -1).put("schema", "archive_${business_date}");
        rejected(dynamicSchema);
    }

    @Test
    void validatesEveryMarkerEvenAfterAnEarlierValidDate()
    {
        for (String sql : List.of(
                "SELECT ${business_date}", "SELECT '${business_date}'", "SELECT DATE '${other}'",
                "SELECT DATE '${business_date}suffix'", "SELECT DATE 'prefix${business_date}'",
                "SELECT DATE '${business_date}''suffix'", "SELECT someDATE '${business_date}'",
                "SELECT t." + DATE, "SELECT DATE'${business_date}'", "SELECT DATE '${BUSINESS_DATE}'",
                "SELECT \"" + DATE + "\"", "SELECT `" + DATE + "`", "SELECT 'DATE ''${business_date}'''",
                "SELECT 1 -- " + DATE, "/* " + DATE + " */ SELECT 1", "/* /* inner */ " + DATE + " */",
                "SELECT " + DATE + ", ${other}", "SELECT " + DATE + " -- " + DATE,
                "SELECT * FROM datalake.${schema}.events", "SELECT '{{ ds }}'", "SELECT ${")) {
            var tasks = job("SELECT " + DATE, -1);
            tasks.addObject().put(FIELD, -1).put("sql", sql);
            rejected(tasks);
        }
        assertEquals(-1, JobBusinessDate.offset(job("/* comment */ SELECT 'x''y', -- note\n" + DATE, -1)));
    }

    @Test
    void requiresRealCalendarDatesAndFiltersMalformedHistoricalValues()
    {
        for (String raw : List.of("1900-01-01", "2024-02-29", "9999-12-31")) {
            assertEquals(raw, JobBusinessDate.parse(raw).toString());
        }
        assertNull(JobBusinessDate.tryParse(null));
        for (String raw : List.of("", "2024-2-09", "2024-02-9", "2024-00-01", "2024-04-31", "1900-02-29",
                "1899-12-31", "+10000-01-01", " 2024-01-01", "2024-01-01T00:00Z", "2024-01-01' --")) {
            assertNull(JobBusinessDate.tryParse(raw));
            assertEquals("INVALID_BUSINESS_DATE", assertThrows(WorkspaceApiException.class, () -> JobBusinessDate.parse(raw)).code());
        }
    }

    private static ArrayNode job(String sql, int offset)
    {
        var tasks = WorkspaceJson.MAPPER.createArrayNode();
        tasks.addObject().put("sql", sql).put(FIELD, offset);
        return tasks;
    }

    private static void rejected(ArrayNode tasks)
    {
        var error = assertThrows(WorkspaceApiException.class, () -> JobBusinessDate.offset(tasks), tasks::toString);
        assertEquals(400, error.status());
        assertEquals("INVALID_BUSINESS_DATE", error.code());
    }
}
