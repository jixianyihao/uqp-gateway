package io.uqp.adapter;

import io.uqp.adapter.QuerySession.Page;
import io.uqp.adapter.QuerySession.PageStatus;
import io.uqp.adapter.QuerySession.State;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuerySessionTest
{
    private static final QuerySession.QueryInfo INFO = new QuerySession.QueryInfo(
            "48", "alice", "public", "rg_default", "ADHOC", "MYSQL", null, "c48", null, "select 1");

    private final List<QuerySession> terminals = new CopyOnWriteArrayList<>();
    private final AtomicLong instanceCachedBytes = new AtomicLong();

    private QuerySession session(long pageBytes, long maxRows, long maxBytes)
    {
        return new QuerySession("q1", AdapterServer.newSlug(), INFO, new QuerySession.Limits(maxRows, maxBytes, 60_000),
                System.currentTimeMillis(), 0, pageBytes, pageBytes, instanceCachedBytes, terminals::add);
    }

    private static List<Object> row(long i)
    {
        return List.of(i, "r" + i);
    }

    @Test
    void jdbcTraceAndEngineIdAreIndependentAndFrozenAtCompletion()
    {
        QuerySession s = session(100, 0, 0);
        s.setJdbcTraceId(" ");
        assertNull(s.jdbcTraceId());
        s.setBackendQueryId("native-id");
        s.setJdbcTraceId("uqp-trace");
        s.setJdbcTraceId("other-marker");
        assertTrue(s.fail("ENGINE_ERROR", "query failed"));
        s.setJdbcTraceId("late-marker");
        assertEquals("uqp-trace", terminals.getFirst().jdbcTraceId());
        assertEquals("native-id", terminals.getFirst().backendQueryId());
        QuerySession untagged = session(100, 0, 0);
        assertTrue(untagged.complete(5));
        untagged.setJdbcTraceId("late-marker");
        assertNull(untagged.jdbcTraceId());
    }

    /** Offers count rows from another thread and completes the query. */
    private static Thread produce(QuerySession s, int count)
    {
        return Thread.ofVirtual().start(() -> {
            try {
                for (long i = 0; i < count; i++) {
                    if (!s.offer(row(i))) {
                        return;
                    }
                }
                s.complete(1);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Test
    void slowProducerAndShortPollsLoseNoRows()
            throws Exception
    {
        // Pages served while rows are still being appended
        QuerySession s = session(300, 0, 0);
        Thread producer = Thread.ofVirtual().start(() -> {
            try {
                for (long i = 0; i < 1_200; i++) {
                    s.offer(row(i));
                    if (i % 37 == 0) {
                        Thread.sleep(1);
                    }
                }
                s.complete(5);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        List<Object> seen = new ArrayList<>();
        Page page;
        long token = 0;
        do {
            QuerySession.PageResult result = s.page(token++, 3);
            assertEquals(PageStatus.OK, result.status());
            page = result.page();
            page.rows().forEach(r -> seen.add(r.get(0)));
        }
        while (!page.terminal());
        producer.join();

        assertEquals(LongStream.range(0, 1_200).boxed().toList(), seen);
        assertEquals(State.FINISHED, page.state());
        assertEquals(1, terminals.size());
    }

    @Test
    void pageServedMidAppendContinuesWhereItStopped()
            throws Exception
    {
        // The reviewed case, 300 rows read at row 120
        QuerySession s = session(1 << 20, 0, 0);
        for (long i = 0; i < 120; i++) {
            s.offer(row(i));
        }
        Page first = s.page(0, 0).page();
        assertEquals(120, first.rows().size());
        assertFalse(first.terminal());
        for (long i = 120; i < 300; i++) {
            s.offer(row(i));
        }
        s.complete(1);
        Page second = s.page(1, 0).page();
        assertEquals(180, second.rows().size());
        assertEquals(120L, second.rows().getFirst().getFirst());
        assertTrue(second.terminal());
    }

    @Test
    void tokensFollowTrinoRules()
            throws Exception
    {
        // Retry gets the same page, older tokens are gone, skipping ahead is unknown
        QuerySession s = session(60, 0, 0);
        Thread producer = produce(s, 30);
        s.page(0, 1_000);
        Page second = s.page(1, 1_000).page();
        assertSame(second, s.page(1, 0).page());
        assertEquals(PageStatus.GONE, s.page(0, 0).status());
        assertEquals(PageStatus.NOT_FOUND, s.page(3, 0).status());

        long token = 1;
        Page last = second;
        while (!last.terminal()) {
            last = s.page(++token, 1_000).page();
        }
        producer.join();
        assertSame(last, s.page(token, 0).page());
        assertEquals(PageStatus.NOT_FOUND, s.page(token + 1, 0).status());
    }

    @Test
    void producerWaitsForTheClientAndDeliveredRowsAreFreed()
            throws Exception
    {
        // The buffer is bounded and drained rows are not kept
        QuerySession s = session(100, 0, 0);
        AtomicLong offered = new AtomicLong();
        CountDownLatch done = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                for (long i = 0; i < 1_000; i++) {
                    s.offer(row(i));
                    offered.incrementAndGet();
                }
                s.complete(1);
                done.countDown();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread.sleep(200);
        assertTrue(offered.get() < 30, "producer must wait once the buffer is full; offered " + offered.get());
        assertTrue(s.bufferedBytes() < 100 + 20);

        long token = 0;
        Page page;
        do {
            page = s.page(token++, 1_000).page();
        }
        while (!page.terminal());
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(0, s.bufferedBytes());
        assertEquals(1_000, s.rowCount());
    }

    @Test
    void stagedAndRetryRowsAreChargedOnceAcrossSessions()
            throws Exception
    {
        QuerySession first = session(100, 0, 0);
        QuerySession second = session(100, 0, 0);
        long one = TrinoType.jsonBytes(row(1)) + 1;
        long two = TrinoType.jsonBytes(row(222)) + 1;
        assertTrue(first.offer(row(1)));
        assertTrue(second.offer(row(222)));
        assertEquals(one + two, instanceCachedBytes.get());
        Page retry = first.page(0, 0).page();
        assertSame(retry, first.page(0, 0).page());
        assertEquals(one + two, instanceCachedBytes.get());
        assertTrue(first.offer(row(222)));
        assertEquals(one + 2 * two, instanceCachedBytes.get());
        first.terminate("ABANDONED_QUERY", "idle");
        first.close(System.currentTimeMillis());
        // Closing immediately releases the cached retry page bytes so canceled/abandoned queries do not pin cache
        assertEquals(two, instanceCachedBytes.get());
        assertEquals(PageStatus.GONE, first.page(0, 0).status());
        assertTrue(first.page(1, 0).page().terminal());
        assertEquals(two, instanceCachedBytes.get());
        assertTrue(second.complete(0));
        assertTrue(second.page(0, 0).page().terminal());
        assertEquals(two, instanceCachedBytes.get());
        assertEquals(two, second.evictLastPageIfClosed());
        assertEquals(0, instanceCachedBytes.get());
        assertEquals(PageStatus.GONE, second.page(0, 0).status());
        second.detachFromCache();
        assertEquals(0, instanceCachedBytes.get());
    }

    @Test
    void pageRacingWithEvictionDoesNotSubtractAnotherSessionsBytes()
            throws Exception
    {
        QuerySession retained = session(100, 0, 0);
        assertTrue(retained.offer(row(7)));
        long retainedBytes = instanceCachedBytes.get();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 50; i++) {
                QuerySession expiring = session(100, 0, 0);
                assertTrue(expiring.offer(row(1)));
                expiring.page(0, 0);
                assertTrue(expiring.offer(row(2)));
                expiring.complete(0);
                CountDownLatch start = new CountDownLatch(1);
                Future<?> page = workers.submit(() -> {
                    start.await();
                    return expiring.page(1, 0);
                });
                Future<?> remove = workers.submit(() -> {
                    start.await();
                    expiring.detachFromCache();
                    return null;
                });
                start.countDown();
                page.get(5, TimeUnit.SECONDS);
                remove.get(5, TimeUnit.SECONDS);
                assertEquals(retainedBytes, instanceCachedBytes.get());
            }
        }
    }

    @Test
    void resultLimitsFailTheQuery()
            throws Exception
    {
        QuerySession byRows = session(1 << 20, 5, 0);
        for (long i = 0; i < 5; i++) {
            assertTrue(byRows.offer(row(i)));
        }
        assertFalse(byRows.offer(row(5)));
        assertEquals(1, byRows.cancelsSent(), "EXCEEDED_RESULT_LIMIT must record cancelSent so reap can retry");
        assertTrue(byRows.cancelSentAtMs() > 0);
        Page page = byRows.page(0, 0).page();
        assertTrue(page.terminal());
        assertEquals(State.FAILED, page.state());
        assertEquals("EXCEEDED_RESULT_LIMIT", page.errorName());
        assertTrue(page.rows().isEmpty(), "no silent truncation");
        assertEquals(1, terminals.size());

        // each row below is 8 bytes of JSON plus its comma in the page
        QuerySession byBytes = session(1 << 20, 0, 20);
        assertTrue(byBytes.offer(row(1)));
        assertTrue(byBytes.offer(row(2)));
        assertFalse(byBytes.offer(row(3)));
        assertEquals("EXCEEDED_RESULT_LIMIT", byBytes.errorName());
    }

    @Test
    void terminatingARunningQueryHappensOnce()
    {
        QuerySession s = session(1 << 20, 0, 0);
        assertTrue(s.terminate("USER_CANCELED", "canceled"));
        assertFalse(s.terminate("USER_CANCELED", "canceled"));
        assertFalse(s.complete(1));
        assertEquals(1, terminals.size());
    }

    @Test
    void terminatingAfterTheEngineFinishedFailsOnlyForTheClient()
            throws Exception
    {
        QuerySession s = session(1 << 20, 0, 0);
        s.offer(row(1));
        s.complete(1);
        // nothing left to cancel in the engine, and no second COMPLETED record
        assertFalse(s.terminate("USER_CANCELED", "canceled"));
        assertEquals(1, terminals.size());
        Page page = s.page(0, 0).page();
        assertEquals(State.FAILED, page.state());
        assertEquals("USER_CANCELED", page.errorName());
    }

    @Test
    void slugHas128RandomBitsAndIsCompared()
    {
        String slug = AdapterServer.newSlug();
        assertTrue(slug.matches("x[0-9a-f]{32}"), slug);
        assertNotEquals(slug, AdapterServer.newSlug());
        QuerySession s = new QuerySession("q1", slug, INFO, new QuerySession.Limits(0, 0, 0), System.currentTimeMillis(), 0, 100, 100, instanceCachedBytes, q -> {});
        assertTrue(s.slugMatches(slug));
        assertFalse(s.slugMatches("x" + "0".repeat(32)));
        assertFalse(s.slugMatches("x"));
        assertFalse(s.slugMatches(null));
    }

    @Test
    void drainWaitsOnlyWhileTheClientStillNeedsTheQuery()
            throws Exception
    {
        QuerySession s = session(1 << 20, 0, 0);
        assertTrue(s.needsDrainWait());
        s.offer(row(1));
        s.complete(1);
        assertTrue(s.needsDrainWait(), "the final page has not been read");
        s.page(0, 0);
        assertFalse(s.needsDrainWait());

        QuerySession failed = session(1 << 20, 0, 0);
        failed.fail("JDBC_EXECUTION_ERROR", "boom");
        assertFalse(failed.needsDrainWait());
    }
}
