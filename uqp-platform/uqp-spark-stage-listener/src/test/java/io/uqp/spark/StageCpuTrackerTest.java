package io.uqp.spark;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class StageCpuTrackerTest {
    public static void main(String[] args) {
        List<StageCpuTracker.Sample> output = new ArrayList<>();
        AtomicLong time = new AtomicLong();
        StageCpuTracker t = new StageCpuTracker(output::add, time::get);
        t.start("op", "alice", "query");
        t.jobStarted("op", 1);
        t.reference("op", 1);
        t.reference("op", 2); // a reused AQE shuffle reference was never submitted
        t.reference("op", 3);
        t.submitted("op", 1, 0);
        t.completed(1, 0, 408_947_566L);
        t.completed(1, 0, 408_947_566L); // duplicate completion does not count twice
        t.submitted("op", 3, 0);
        t.finished("op"); // allow job and stage terminal events to arrive later
        t.closed("op"); // OperationClosed after OperationFinished must not discard the pending sample
        assert output.isEmpty();
        t.completed(3, 0, 107_015_185L);
        t.jobEnded(1, true);
        assert output.equals(List.of(new StageCpuTracker.Sample("query", "alice", 516L)));
        t.finished("op");
        t.closed("op");

        // Shared stage conflict discards both operations without emitting
        t.start("op2", "alice", "query2");
        t.start("op3", "bob", "query3");
        t.reference("op2", 5);
        t.reference("op3", 5); // ambiguous ownership
        t.submitted("op3", 5, 0);
        t.completed(5, 0, 123_000_000L);
        t.finished("op2");
        t.finished("op3");
        assert t.skipped == 2 && output.size() == 1;

        // Stage retries (attempt > 0) accumulate CPU across attempts
        t.start("op4", "bob", "query4");
        t.jobStarted("op4", 4);
        t.reference("op4", 6);
        t.submitted("op4", 6, 0);
        t.completed(6, 0, 200_000_000L);
        t.submitted("op4", 6, 1);
        t.completed(6, 1, 300_000_000L);
        t.completed(6, 1, 300_000_000L); // duplicate completion of retry attempt does not count twice
        t.jobEnded(4, true);
        t.finished("op4");
        assert t.skipped == 2 && output.size() == 2;
        assert output.get(1).equals(new StageCpuTracker.Sample("query4", "bob", 500L));

        // OperationCanceled / OperationFailed emits accumulated CPU when > 0
        t.start("op-cancel", "carol", "query-cancel");
        t.jobStarted("op-cancel", 10);
        t.reference("op-cancel", 10);
        t.reference("op-cancel", 11);
        t.submitted("op-cancel", 10, 0);
        t.completed(10, 0, 250_000_000L);
        t.submitted("op-cancel", 11, 0);
        t.abandon("op-cancel");
        assert output.size() == 3;
        assert output.get(2).equals(new StageCpuTracker.Sample("query-cancel", "carol", 250L));
        t.jobEnded(10, false); // already emitted, no duplicate
        assert output.size() == 3;

        // Failed job emits accumulated CPU when > 0
        t.start("op-fail-job", "dave", "query-fail-job");
        t.jobStarted("op-fail-job", 12);
        t.reference("op-fail-job", 12);
        t.submitted("op-fail-job", 12, 0);
        t.completed(12, 0, 175_000_000L);
        t.jobEnded(12, false);
        assert output.size() == 4;
        assert output.get(3).equals(new StageCpuTracker.Sample("query-fail-job", "dave", 175L));

        // Canceled / failed operation with 0 accumulated CPU is discarded
        t.start("op-cancel-zero", "eve", "query-cancel-zero");
        t.jobStarted("op-cancel-zero", 13);
        t.abandon("op-cancel-zero");
        assert t.skipped == 3 && output.size() == 4;

        // OperationClosed before OperationFinished discards the operation
        t.start("op-closed-early", "frank", "query-closed-early");
        t.reference("op-closed-early", 14);
        t.submitted("op-closed-early", 14, 0);
        t.completed(14, 0, 100_000_000L);
        t.closed("op-closed-early");
        assert t.skipped == 4 && output.size() == 4;

        // Empty stage (0 nanos) emits cleanly without discarding
        t.start("op-empty", "grace", "query-empty");
        t.jobStarted("op-empty", 15);
        t.reference("op-empty", 15);
        t.submitted("op-empty", 15, 0);
        t.completed(15, 0, 0L);
        t.jobEnded(15, true);
        t.finished("op-empty");
        assert output.size() == 5;
        assert output.get(4).equals(new StageCpuTracker.Sample("query-empty", "grace", 0L));

        // Overflow still discards without emitting
        t.start("op-overflow", "heidi", "query-overflow");
        t.reference("op-overflow", 16);
        t.reference("op-overflow", 17);
        t.submitted("op-overflow", 16, 0);
        t.completed(16, 0, Long.MAX_VALUE - 10);
        t.submitted("op-overflow", 17, 0);
        t.completed(17, 0, 100L);
        t.finished("op-overflow");
        assert t.skipped == 5 && output.size() == 5;

        // Null/blank jobTag is guarded safely
        t.start(null, "alice", "query-null");
        t.start("  ", "alice", "query-blank");
        t.jobStarted(null, 99);
        t.finished(null);
        t.abandon(" ");
        t.closed(null);
        assert t.skipped == 5 && output.size() == 5;

        // Stale operations are swept after MAX_AGE
        t.start("op5", "alice", "query5");
        t.reference("op5", 7);
        t.submitted("op5", 7, 0);
        time.set(Duration.ofHours(7).toNanos());
        t.start("op6", "alice", "query6");
        t.completed(7, 0, 100_000_000L);
        t.finished("op5");
        assert t.skipped == 6 && output.size() == 5;
    }
}
