package io.uqp.console.tenant;

import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 平台单查询上限: only the two run-time ceilings; the gateway applies the smaller of the group's value and the ceiling. */
class QueryCeilingTest
{
    @Test
    void theDefaultsAreOneDayForTrinoAndThreeHoursForSpark()
    {
        assertEquals(new QueryCeiling(86_400, 10_800), QueryCeiling.DEFAULTS);
    }

    @Test
    void theGatewayUsesTheSmallerValueOrTheCeilingWhenTheGroupLeavesItEmpty()
    {
        assertEquals(120, QueryCeiling.effective(120, 3600));
        assertEquals(3600, QueryCeiling.effective(7200, 3600), "a group cannot run longer than the ceiling");
        assertEquals(3600, QueryCeiling.effective(null, 3600), "an empty group value means the ceiling");
    }

    @Test
    void aBodyChangesOnlyTheFieldsItNames()
    {
        QueryCeiling current = new QueryCeiling(7200, 10_800);
        assertEquals(new QueryCeiling(3600, 10_800), QueryCeiling.fromBody(Json.tryParse("{\"trinoMaxRunTimeSec\":3600}"), current));
        assertEquals(new QueryCeiling(7200, 600), QueryCeiling.fromBody(Json.tryParse("{\"sparkMaxRunTimeSec\":\"600\"}"), current));
        assertEquals(current, QueryCeiling.fromBody(Json.tryParse("{}"), current));
    }

    @Test
    void ceilingsAreWholeSecondsOfAtLeastOne()
    {
        QueryCeiling current = QueryCeiling.DEFAULTS;
        for (String bad : List.of("{\"trinoMaxRunTimeSec\":0}", "{\"trinoMaxRunTimeSec\":1.5}", "{\"trinoMaxRunTimeSec\":null}", "{\"trinoMaxRunTimeSec\":\"x\"}")) {
            ApiException e = assertThrows(ApiException.class, () -> QueryCeiling.fromBody(Json.tryParse(bad), current), bad);
            assertEquals("trinoMaxRunTimeSec", e.field());
        }
        assertEquals("sparkMaxRunTimeSec", assertThrows(ApiException.class,
                () -> QueryCeiling.fromBody(Json.tryParse("{\"sparkMaxRunTimeSec\":-1}"), current)).field());
    }

    @Test
    void storedRowsAndJsonUseTheContractNames()
    {
        QueryCeiling c = QueryCeiling.fromRow(Map.of("id", 1, "trino_max_run_time_sec", 600, "spark_max_run_time_sec", 1800));
        assertEquals(new QueryCeiling(600, 1800), c);
        assertEquals(List.of("trinoMaxRunTimeSec", "sparkMaxRunTimeSec"), List.copyOf(c.json().keySet()));
        assertEquals(List.of("trino_max_run_time_sec", "spark_max_run_time_sec"), List.copyOf(c.columns().keySet()));
    }
}
