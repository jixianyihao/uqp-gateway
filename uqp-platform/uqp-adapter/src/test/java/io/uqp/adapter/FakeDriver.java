package io.uqp.adapter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Engine driver scripted per SQL text; records requests and cancels. */
final class FakeDriver
        implements QueryEngineDriver
{
    interface Behavior
    {
        void run(ExecutionRequest request, ResultSink sink)
                throws Exception;
    }

    static final List<ColumnDef> COLUMNS = List.of(new ColumnDef("id", TrinoType.BIGINT), new ColumnDef("name", TrinoType.VARCHAR));

    final List<ExecutionRequest> requests = new CopyOnWriteArrayList<>();
    final List<ConnectionCache.ConnectionSpec> connections = new CopyOnWriteArrayList<>();
    final List<String> cancels = new CopyOnWriteArrayList<>();
    final AtomicInteger active = new AtomicInteger();
    private final Map<String, Behavior> behaviors = new ConcurrentHashMap<>();

    void on(String sql, Behavior behavior)
    {
        behaviors.put(sql, behavior);
    }

    long cancelCount(String queryId)
    {
        return cancels.stream().filter(queryId::equals).count();
    }

    /** Emits one row, then ignores engine cancels until the given number has arrived (a lost or ignored cancel). */
    Behavior untilCancelledTimes(int times)
    {
        return (request, sink) -> {
            sink.onColumns(COLUMNS);
            sink.onRow(List.of(0L, "row-0"));
            while (cancelCount(request.queryId()) < times) {
                Thread.sleep(5);
            }
        };
    }

    @Override
    public String kind()
    {
        return "DB";
    }

    @Override
    public void execute(ExecutionRequest request, ConnectionCache.ConnectionSpec conn, ResultSink sink)
    {
        requests.add(request);
        connections.add(conn);
        active.incrementAndGet();
        try {
            behaviors.getOrDefault(request.sql(), rows(1)).run(request, sink);
        }
        catch (Exception e) {
            sink.onFailed("FAKE_ERROR", String.valueOf(e));
        }
        finally {
            active.decrementAndGet();
        }
    }

    @Override
    public void cancel(String queryId)
    {
        cancels.add(queryId);
    }

    static Behavior rows(int count)
    {
        return slowRows(count, Integer.MAX_VALUE, 0);
    }

    /** Emits rows, pausing every {@code every} rows. */
    static Behavior slowRows(int count, int every, long pauseMs)
    {
        return (request, sink) -> {
            sink.onColumns(COLUMNS);
            for (long i = 0; i < count; i++) {
                if (!sink.onRow(List.of(i, "row-" + i))) {
                    return;
                }
                if (pauseMs > 0 && (i + 1) % every == 0) {
                    Thread.sleep(pauseMs);
                }
            }
            sink.onCompleted(1);
        };
    }

    /** Emits one row and runs until the shell stops it; then needs lingerMs more, like a slow engine cancel. */
    static Behavior untilCancelled(long lingerMs)
    {
        return rowsThenUntilCancelled(1, lingerMs);
    }

    static Behavior rowsThenUntilCancelled(int count, long lingerMs)
    {
        return (request, sink) -> {
            sink.onColumns(COLUMNS);
            for (long i = 0; i < count; i++) {
                if (!sink.onRow(List.of(i, "row-" + i))) {
                    break;
                }
            }
            while (!sink.isCancelled()) {
                Thread.sleep(5);
            }
            Thread.sleep(lingerMs);
        };
    }
}
