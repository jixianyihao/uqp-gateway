package io.uqp.adapter;

import java.util.List;

/**
 * Engine driver SPI shared by {@code db-adapter} (JDBC: MySQL/ClickHouse/Doris)
 * and {@code spark-adapter} (Spark Connect). The shell owns the protocol, limits and audit;
 * a driver runs the statement and streams encoded rows into the sink.
 */
public interface QueryEngineDriver
        extends AutoCloseable
{
    record ColumnDef(String name, TrinoType type) {}

    /**
     * @param catalog session catalog (X-Trino-Catalog), may be null
     * @param schema session schema (X-Trino-Schema), may be null; unqualified names resolve in it when set
     * @param maxRows result row guard (0 = none); a driver may ask the engine for at most maxRows + 1 rows
     */
    record ExecutionRequest(
            String queryId,
            String cid,
            String catalog,
            String schema,
            String sql,
            List<Object> params,
            String user,
            String workload,
            boolean readOnly,
            int maxRunTimeSec,
            long maxRows) {}

    interface ResultSink
    {
        void onColumns(List<ColumnDef> columns);

        /** Hands over one row encoded with the column types; blocks while the client is behind. False means stop. */
        boolean onRow(List<Object> row);

        void onCompleted(long cpuTimeMs);

        void onFailed(String errorName, String message);

        /** True once the shell has stopped the query (cancel, limit, idle, shutdown). */
        boolean isCancelled();
    }

    String kind();

    void execute(ExecutionRequest request, ConnectionCache.ConnectionSpec conn, ResultSink sink);

    /** Stops the engine work of a running query. */
    void cancel(String queryId);

    @Override
    default void close() {}
}
