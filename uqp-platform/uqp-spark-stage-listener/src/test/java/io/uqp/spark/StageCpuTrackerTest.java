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
        assert output.isEmpty();
        t.completed(3, 0, 107_015_185L);
        t.jobEnded(1, true);
        assert output.equals(List.of(new StageCpuTracker.Sample("query", "alice", 516L)));
        t.finished("op");

        t.start("op2", "alice", "query2");
        t.start("op3", "bob", "query3");
        t.reference("op2", 5);
        t.reference("op3", 5); // ambiguous ownership
        t.submitted("op3", 5, 0);
        t.completed(5, 0, 123_000_000L);
        t.finished("op2");
        t.finished("op3");
        assert t.skipped == 2 && output.size() == 1;

        t.start("op4", "bob", "query4");
        t.reference("op4", 6);
        t.submitted("op4", 6, 1); // first attempt not fully observable
        t.completed(6, 1, 123_000L);
        t.finished("op4");
        assert t.skipped == 3 && output.size() == 1;
        t.start("op5", "alice", "query5");
        t.reference("op5", 7);
        t.submitted("op5", 7, 0);
        time.set(Duration.ofHours(7).toNanos());
        t.start("op6", "alice", "query6");
        t.completed(7, 0, 100_000_000L);
        t.finished("op5");
        assert t.skipped == 4 && output.size() == 1;
    }
}
