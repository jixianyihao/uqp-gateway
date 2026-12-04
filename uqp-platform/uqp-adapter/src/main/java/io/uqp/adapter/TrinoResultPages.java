package io.uqp.adapter;

import io.trino.client.Column;
import io.trino.client.QueryData;
import io.trino.client.QueryError;
import io.trino.client.QueryResults;
import io.trino.client.StatementStats;
import io.trino.client.TypedQueryData;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QuerySession.Page;
import io.uqp.adapter.QuerySession.State;

import java.net.URI;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;

final class TrinoResultPages
{
    static final String EXECUTING_PATH = "/v1/statement/executing/";

    private TrinoResultPages() {}

    /**
     * The Trino QueryResults of a page. It writes id, infoUri and nextUri before columns and data: the gateway looks
     * for nextUri in the first 4 KB. Both URIs are resolved against the request URL, the gateway address the client used.
     */
    static QueryResults results(URI requestUrl, QuerySession session, Page page, long nowMs)
    {
        List<ColumnDef> defs = session.columns();
        List<Column> columns = defs.isEmpty() ? null : defs.stream().map(c -> c.type().column(c.name())).toList();
        // Trino clients refuse rows without columns
        QueryData data = columns == null || page.rows().isEmpty() ? null : TypedQueryData.of(page.rows());
        return new QueryResults(
                session.queryId,
                requestUrl.resolve("/ui/query.html?" + session.queryId),
                null,
                page.terminal() ? null : requestUrl.resolve(EXECUTING_PATH + session.queryId + "/" + session.slug + "/" + (page.token() + 1)),
                columns,
                data,
                stats(session, page, nowMs),
                page.state() == State.FAILED ? queryError(page.errorName(), page.errorMessage()) : null,
                List.of(),
                null,
                OptionalLong.empty());
    }

    private static StatementStats stats(QuerySession session, Page page, long nowMs)
    {
        long end = page.terminal() && session.endTimeMs() > 0 ? session.endTimeMs() : nowMs;
        long elapsed = Math.max(1L, end - session.createdAtMs);
        // one node; splits, input, memory and spill are not measured and stay 0
        return StatementStats.builder()
                .setState(page.state().name())
                .setQueued(false)
                .setScheduled(true)
                .setProgressPercentage(OptionalDouble.empty())
                .setRunningPercentage(OptionalDouble.empty())
                .setNodes(1)
                .setCpuTimeMillis(session.cpuTimeMs())
                .setWallTimeMillis(elapsed)
                .setQueuedTimeMillis(session.queuedMs)
                .setElapsedTimeMillis(elapsed)
                .setProcessedRows(session.rowCount())
                .setProcessedBytes(session.totalBytes())
                .build();
    }

    /** The error of a failed query, with Trino's standard error code where one exists. */
    static QueryError queryError(String name, String message)
    {
        String errorName = name == null ? "GENERIC_INTERNAL_ERROR" : name;
        int code;
        String type;
        switch (errorName) {
            case "USER_CANCELED" -> {
                code = 3;
                type = "USER_ERROR";
            }
            case "ABANDONED_QUERY" -> {
                code = 2;
                type = "USER_ERROR";
            }
            case "EXCEEDED_TIME_LIMIT" -> {
                code = 131075;
                type = "INSUFFICIENT_RESOURCES";
            }
            case "EXCEEDED_RESULT_LIMIT" -> {
                code = 131072;
                type = "INSUFFICIENT_RESOURCES";
            }
            case "INSTANCE_STOPPING", "ADAPTER_ERROR", "GENERIC_INTERNAL_ERROR" -> {
                code = 65536;
                type = "INTERNAL_ERROR";
            }
            default -> {
                code = 0;
                type = "USER_ERROR";
            }
        }
        return new QueryError(message == null ? "查询失败" : message, null, code, errorName, type, null, null);
    }
}
