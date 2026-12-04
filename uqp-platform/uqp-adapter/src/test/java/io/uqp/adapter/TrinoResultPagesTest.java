package io.uqp.adapter;

import io.trino.client.QueryResults;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TrinoResultPagesTest
{
    @Test
    void runningPageUsesRequestTimeAndTerminalPageKeepsCompletionTime()
            throws InterruptedException
    {
        URI request = URI.create("https://gateway.example/v1/statement");
        long createdAtMs = 1_000;
        QuerySession session = new QuerySession("q1", "slug",
                new QuerySession.QueryInfo("48", "alice", "public", "group", "ADHOC", "MYSQL", null, "c48", null, "SELECT 1"),
                new QuerySession.Limits(0, 0, 0), createdAtMs, 5, 100, 100, new AtomicLong(), ignored -> {});
        QueryResults running = TrinoResultPages.results(request, session, session.page(0, 0).page(), createdAtMs + 42);
        assertEquals(42, running.getStats().getElapsedTimeMillis());
        assertEquals(URI.create("https://gateway.example/v1/statement/executing/q1/slug/1"), running.getNextUri());

        session.complete(7);
        QueryResults finished = TrinoResultPages.results(request, session, session.page(1, 0).page(), session.endTimeMs() + 500);
        assertEquals(session.endTimeMs() - createdAtMs, finished.getStats().getElapsedTimeMillis());
        assertEquals(7, finished.getStats().getCpuTimeMillis());
        assertNull(finished.getNextUri());
    }

    @Test
    void queryErrorsUseTrinoStandardCodes()
    {
        assertEquals(131075, TrinoResultPages.queryError("EXCEEDED_TIME_LIMIT", "x").getErrorCode());
        assertEquals("INSUFFICIENT_RESOURCES", TrinoResultPages.queryError("EXCEEDED_RESULT_LIMIT", "x").getErrorType());
        assertEquals(65536, TrinoResultPages.queryError("INSTANCE_STOPPING", "x").getErrorCode());
        assertEquals("GENERIC_INTERNAL_ERROR", TrinoResultPages.queryError(null, null).getErrorName());
        assertEquals("查询失败", TrinoResultPages.queryError(null, null).getMessage());
        assertEquals("USER_ERROR", TrinoResultPages.queryError("JDBC_EXECUTION_ERROR", "x").getErrorType());
    }
}
