package io.uqp.spark;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Called serially on Spark's external-listener queue. Tracks stages, never tasks or SQL text. */
final class StageCpuTracker {
    record Sample(String queryId, String account, long cpuMs) {}

    private static final int MAX_OPERATIONS = 4096;
    private static final int MAX_ENTRIES = 65536;
    private static final long MAX_AGE = Duration.ofHours(6).toNanos();
    private static final long SWEEP_INTERVAL = Duration.ofMinutes(1).toNanos();

    private static final class Operation {
        final String tag;
        final String account;
        final String queryId;
        final long started;
        final Set<Integer> references = new HashSet<>();
        final Set<Integer> openJobs = new HashSet<>();
        final Set<Integer> submitted = new HashSet<>();
        final Set<Integer> completed = new HashSet<>();
        long cpuNanos;
        boolean finished;

        Operation(String tag, String account, String queryId, long started) {
            this.tag = tag;
            this.account = account;
            this.queryId = queryId;
            this.started = started;
        }
    }

    private final Map<String, Operation> operations = new HashMap<>();
    private final Map<String, Operation> queryIds = new HashMap<>();
    private final Map<Integer, Operation> jobs = new HashMap<>();
    private final Map<Integer, Operation> stages = new HashMap<>();
    private final Consumer<Sample> output;
    private final LongSupplier clock;
    private long lastSweep;
    long skipped;

    StageCpuTracker(Consumer<Sample> output, LongSupplier clock) {
        this.output = output;
        this.clock = clock;
        this.lastSweep = clock.getAsLong();
    }

    void start(String tag, String account, String queryId) {
        long now = clock.getAsLong();
        if (now - lastSweep >= SWEEP_INTERVAL) {
            lastSweep = now;
            for (Operation op : operations.values().toArray(Operation[]::new)) {
                if (now - op.started >= MAX_AGE) discard(op);
            }
        }
        Operation sameTag = operations.get(tag);
        Operation sameId = queryIds.get(queryId);
        if (sameTag != null || sameId != null) {
            discard(sameTag);
            if (sameId != sameTag) discard(sameId);
            return;
        }
        if (operations.size() >= MAX_OPERATIONS) {
            skipped++;
            return;
        }
        Operation op = new Operation(tag, account, queryId, now);
        operations.put(tag, op);
        queryIds.put(queryId, op);
    }

    void jobStarted(String tag, int id) {
        Operation op = operations.get(tag);
        if (op == null) return;
        if (jobs.size() >= MAX_ENTRIES || !op.openJobs.add(id)) {
            discard(op);
            return;
        }
        jobs.put(id, op);
    }

    void reference(String tag, int stageId) {
        Operation op = operations.get(tag);
        Operation previous = stages.get(stageId);
        if (previous != null && previous != op) {
            // Two concurrent jobs can reference the same shuffle stage. Never charge both.
            discard(previous);
            discard(op);
            return;
        }
        if (op == null || previous != null) return;
        if (stages.size() >= MAX_ENTRIES) {
            discard(op);
            return;
        }
        op.references.add(stageId);
        stages.put(stageId, op);
    }

    void submitted(String tag, int stageId, int attempt) {
        Operation op = operations.get(tag);
        Operation expected = stages.get(stageId);
        if (expected != op) {
            // Missing JobStart, or a concurrently shared stage with another owner.
            discard(expected);
            discard(op);
            return;
        }
        if (op != null && (attempt != 0 || !op.submitted.add(stageId))) discard(op);
    }

    void completed(int stageId, int attempt, long nanos) {
        Operation op = stages.get(stageId);
        if (op == null) return;
        if (attempt != 0 || nanos < 0 || !op.submitted.contains(stageId)
                || nanos > Long.MAX_VALUE - op.cpuNanos) {
            discard(op);
            return;
        }
        if (op.completed.add(stageId)) op.cpuNanos += nanos;
        emitIfReady(op);
    }

    void jobEnded(int id, boolean succeeded) {
        Operation op = jobs.remove(id);
        if (op == null) return;
        op.openJobs.remove(id);
        if (succeeded) emitIfReady(op);
        else discard(op);
    }

    void finished(String tag) {
        Operation op = operations.get(tag);
        if (op == null) return;
        op.finished = true;
        emitIfReady(op);
    }

    void abandon(String tag) {
        discard(operations.get(tag));
    }

    private void emitIfReady(Operation op) {
        if (!op.finished || !op.openJobs.isEmpty() || op.submitted.isEmpty()
                || op.completed.size() != op.submitted.size()) return;
        long ms = op.cpuNanos / 1_000_000L;
        if (op.cpuNanos % 1_000_000L >= 500_000L) ms++;
        remove(op);
        output.accept(new Sample(op.queryId, op.account, ms));
    }

    private void discard(Operation op) {
        if (op != null) {
            skipped++;
            remove(op);
        }
    }

    private void remove(Operation op) {
        operations.remove(op.tag);
        queryIds.remove(op.queryId);
        for (int id : op.openJobs) jobs.remove(id);
        for (int id : op.references) stages.remove(id);
    }
}
