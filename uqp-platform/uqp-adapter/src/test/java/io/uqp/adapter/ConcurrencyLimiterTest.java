package io.uqp.adapter;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrencyLimiterTest
{
    @Test
    void capIsPerDatasource()
            throws Exception
    {
        // R18: a busy database does not starve the others
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(10);
        ConcurrencyLimiter.Permit first = limiter.tryAcquire("48", 2, 0);
        assertNotNull(first);
        assertNotNull(limiter.tryAcquire("48", 2, 0));
        assertNull(limiter.tryAcquire("48", 2, 0));
        assertNotNull(limiter.tryAcquire("49", 2, 0));

        first.release();
        first.release();
        assertEquals(1, limiter.inFlight("48"));
        assertNotNull(limiter.tryAcquire("48", 2, 0));
    }

    @Test
    void instanceCapBoundsAllDatasources()
            throws Exception
    {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(2);
        assertNotNull(limiter.tryAcquire("1", 100, 0));
        assertNotNull(limiter.tryAcquire("2", 100, 0));
        assertNull(limiter.tryAcquire("3", 100, 0));
        assertEquals(2, limiter.inFlight());
    }

    @Test
    void waitsForAFreeSlotUpToTheLimit()
            throws Exception
    {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(1);
        ConcurrencyLimiter.Permit held = limiter.tryAcquire("48", 1, 0);
        long start = System.nanoTime();
        assertNull(limiter.tryAcquire("48", 1, 150));
        assertTrue(System.nanoTime() - start >= 140_000_000L);

        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(100);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            held.release();
        });
        assertNotNull(limiter.tryAcquire("48", 1, 5_000));
    }

    @Test
    void concurrentSubmitsNeverExceedTheCap()
            throws Exception
    {
        // R18: the old check-then-act let concurrent submits past the cap
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(100);
        AtomicInteger current = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                pool.submit(() -> {
                    ConcurrencyLimiter.Permit permit = limiter.tryAcquire("48", 3, 5_000);
                    if (permit == null) {
                        return null;
                    }
                    max.accumulateAndGet(current.incrementAndGet(), Math::max);
                    Thread.sleep(2);
                    current.decrementAndGet();
                    permit.release();
                    return null;
                });
            }
        }
        assertTrue(max.get() <= 3, "max in flight " + max.get());
        assertEquals(0, limiter.inFlight());
    }
}
