package io.uqp.console.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.db.Rows;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.jdbi.v3.core.Handle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 平台单查询上限 (uqp_query_ceiling, one row with id 1): the longest a single Trino query and a single Spark query may
 * run. The gateway sends the smaller of the resource group's value and this ceiling, and the ceiling when the group
 * leaves it empty, so a group never needs to be checked against it. CPU, scan and memory have no platform ceiling;
 * each cluster guards those itself.
 */
public record QueryCeiling(int trinoMaxRunTimeSec, int sparkMaxRunTimeSec)
{
    /** Written at the first start: Spark 3 hours; Trino one day, for the platform admin to tighten. */
    public static final QueryCeiling DEFAULTS = new QueryCeiling(86_400, 10_800);

    private record Input(
            @NotNull(message = "单个 Trino 查询最长运行时间上限（秒）不能为空")
            @Min(value = 1, message = "单个 Trino 查询最长运行时间上限（秒）不能小于 1")
            Integer trinoMaxRunTimeSec,
            @NotNull(message = "单个 Spark 查询最长运行时间上限（秒）不能为空")
            @Min(value = 1, message = "单个 Spark 查询最长运行时间上限（秒）不能小于 1")
            Integer sparkMaxRunTimeSec) {}

    public static Optional<QueryCeiling> load(Handle h)
    {
        return h.createQuery("SELECT * FROM uqp_query_ceiling WHERE id = 1").mapToMap().findOne().map(QueryCeiling::fromRow);
    }

    public static QueryCeiling loadOrDefaults(Handle h)
    {
        return load(h).orElse(DEFAULTS);
    }

    public static QueryCeiling fromRow(Map<String, Object> row)
    {
        return new QueryCeiling(
                Rows.intOr(row.get("trino_max_run_time_sec"), DEFAULTS.trinoMaxRunTimeSec),
                Rows.intOr(row.get("spark_max_run_time_sec"), DEFAULTS.sparkMaxRunTimeSec));
    }

    /** Fields absent from the body keep their current value; present ones must be whole numbers of at least 1 second. */
    public static QueryCeiling fromBody(JsonNode body, QueryCeiling current)
    {
        Input in = Validation.merge(body, current.json(), Input.class);
        return new QueryCeiling(in.trinoMaxRunTimeSec(), in.sparkMaxRunTimeSec());
    }

    /** What the gateway applies for a group's value: the smaller of the two, or the ceiling when the group leaves it empty. */
    public static int effective(Integer groupValue, int ceiling)
    {
        return groupValue == null ? ceiling : Math.min(groupValue, ceiling);
    }

    public Map<String, Object> json()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("trinoMaxRunTimeSec", trinoMaxRunTimeSec);
        m.put("sparkMaxRunTimeSec", sparkMaxRunTimeSec);
        return m;
    }

    /** Column name to value, for INSERT / UPDATE. */
    public Map<String, Object> columns()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("trino_max_run_time_sec", trinoMaxRunTimeSec);
        m.put("spark_max_run_time_sec", sparkMaxRunTimeSec);
        return m;
    }
}
