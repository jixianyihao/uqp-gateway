package io.uqp.adapter;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Admission control of one adapter instance: a cap per datasource (cid) taken from the request,
 * bounded by the instance-wide cap. A query holds its permit until engine work and audit handoff have both returned.
 */
final class ConcurrencyLimiter
{
    private final int instanceCap;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition released = lock.newCondition();
    private final Map<String, Integer> inFlight = new HashMap<>();
    private int total;

    ConcurrencyLimiter(int instanceCap)
    {
        this.instanceCap = Math.max(1, instanceCap);
    }

    /** Waits up to waitMs for a free slot; returns null when none frees up in time. */
    Permit tryAcquire(String cid, int cidCap, long waitMs)
            throws InterruptedException
    {
        int cap = Math.max(1, Math.min(cidCap, instanceCap));
        long nanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, waitMs));
        lock.lock();
        try {
            while (total >= instanceCap || inFlight.getOrDefault(cid, 0) >= cap) {
                if (nanos <= 0) {
                    return null;
                }
                nanos = released.awaitNanos(nanos);
            }
            total++;
            inFlight.merge(cid, 1, Integer::sum);
            return new Permit(cid);
        }
        finally {
            lock.unlock();
        }
    }

    int inFlight()
    {
        lock.lock();
        try {
            return total;
        }
        finally {
            lock.unlock();
        }
    }

    int inFlight(String cid)
    {
        lock.lock();
        try {
            return inFlight.getOrDefault(cid, 0);
        }
        finally {
            lock.unlock();
        }
    }

    private void release(String cid)
    {
        lock.lock();
        try {
            total--;
            inFlight.computeIfPresent(cid, (k, n) -> n <= 1 ? null : n - 1);
            released.signalAll();
        }
        finally {
            lock.unlock();
        }
    }

    final class Permit
    {
        private final String cid;
        private final AtomicBoolean done = new AtomicBoolean();

        private Permit(String cid)
        {
            this.cid = cid;
        }

        /** Idempotent. */
        void release()
        {
            if (done.compareAndSet(false, true)) {
                ConcurrencyLimiter.this.release(cid);
            }
        }
    }
}
