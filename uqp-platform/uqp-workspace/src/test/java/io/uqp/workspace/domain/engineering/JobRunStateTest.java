package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.RetentionCleaner;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class JobRunStateTest
{
    private final String schema = "ws_runs_" + UUID.randomUUID().toString().replace("-", "");
    private Jdbi db;
    private EngineeringStore store;

    @BeforeEach
    void start()
    {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
        data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
        db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        data.setCurrentSchema(schema);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        store = new EngineeringStore(db);
        db.useHandle(h -> h.execute("INSERT INTO ws_job (id,tenant,name,owner) VALUES ('job','sales','orders','alice')"));
    }

    @AfterEach
    void stop()
    {
        if (db != null) {
            db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }

    @Test
    void retentionKeepsOldReservationsAndRunningJobsUntilTheyFinish()
    {
        db.useHandle(h -> h.execute("""
                INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,trigger_type,status,started_at)
                SELECT id,'job','日报','sales','alice',trigger_type,status,now() - age * INTERVAL '1 day'
                FROM (VALUES
                    ('queued','BACKFILL','QUEUED',90), ('running','BACKFILL','RUNNING',90),
                    ('manual','MANUAL','RUNNING',90), ('cancelled','BACKFILL','CANCELLED',90),
                    ('failed','BACKFILL','FAILED',90), ('done','MANUAL','SUCCEEDED',90), ('recent','MANUAL','SUCCEEDED',1)
                ) AS fixture(id,trigger_type,status,age)
                """));
        try (var cleaner = new RetentionCleaner(db, 30, 30)) {
            assertEquals(3, cleaner.runOnce().get("ws_job_run"));
            assertEquals(List.of("manual", "queued", "recent", "running"),
                    db.withHandle(h -> h.createQuery("SELECT id FROM ws_job_run ORDER BY id").mapTo(String.class).list()));
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='CANCELLED' WHERE id='queued'"));
            assertEquals(1, cleaner.runOnce().get("ws_job_run"));
        }
    }

    @Test
    void retentionKeepsTheSourceThroughConcurrentEnqueueAndUntilTheLastRepairExpires() throws Exception
    {
        db.useHandle(h -> h.execute("""
                INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,trigger_type,status,started_at)
                VALUES ('source','job','日报','sales','alice','MANUAL','FAILED',now() - INTERVAL '100 days')
                """));
        try (var cleaner = new RetentionCleaner(db, 30, 30); var h = db.open()) {
            h.begin();
            // The queue holds a shared source lock. The cleaner cannot see the uncommitted link yet.
            h.createQuery("SELECT id FROM ws_job_run WHERE id='source' FOR SHARE").mapTo(String.class).one();
            h.execute("""
                    INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,trigger_type,status,started_at)
                    SELECT id,'job','日报','sales','alice','REPAIR',status,now() - age * INTERVAL '1 day'
                    FROM (VALUES ('expired','FAILED',90),('queued','QUEUED',90),('recent','SUCCEEDED',1))
                        AS fixture(id,status,age)
                    """);
            h.execute("""
                    INSERT INTO ws_job_repair (repair_run_id,source_run_id,request_key,request_sha256,selected_keys,effective_keys)
                    SELECT id,'source',gen_random_uuid(),repeat('a',64),'["daily"]','["daily"]'
                    FROM ws_job_run WHERE trigger_type='REPAIR'
                    """);
            var overlapping = CompletableFuture.supplyAsync(cleaner::runOnce);
            assertEquals(0, overlapping.get(5, TimeUnit.SECONDS).get("ws_job_run"));
            h.commit();
            assertEquals(1, cleaner.runOnce().get("ws_job_run"));
            assertEquals(List.of("queued", "recent", "source"),
                    h.createQuery("SELECT id FROM ws_job_run ORDER BY id").mapTo(String.class).list());
            h.execute("UPDATE ws_job_run SET status='FAILED' WHERE id='queued'");
            assertEquals(1, cleaner.runOnce().get("ws_job_run"));
            assertEquals(List.of("source"), h.createQuery("SELECT source_run_id FROM ws_job_repair").mapTo(String.class).list());
            h.execute("UPDATE ws_job_run SET started_at=now()-INTERVAL '60 days' WHERE id='recent'");
            assertEquals(2, cleaner.runOnce().get("ws_job_run"));
            assertEquals(0, h.createQuery("SELECT count(*) FROM ws_job_run").mapTo(int.class).one());
        }
    }

    @Test
    void manualStartWaitsForCommittedBackfillAndReservesOnlyItsOwnDate() throws Exception
    {
        var owner = new AuthenticatedUser(null, new IdentitySnapshot("alice", List.of(), "sales", "sales", "",
                1, 1, "", false, "", false, List.of(), List.of(), null, 60, ""));
        LocalDate day = LocalDate.of(2026, 12, 12);
        store.updateJob(owner, "job", WorkspaceJson.tryParse("""
                {"tasks":[{"name":"汇总","sql":"SELECT DATE '${business_date}'","businessDateOffsetDays":-1}]}
                """));
        var prepared = store.prepareRun(owner, "job", false);
        try (var h = db.open()) {
            h.begin();
            h.createQuery("SELECT id FROM ws_job WHERE id='job' FOR UPDATE").mapTo(String.class).one();
            h.execute("""
                    INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,trigger_type,status,task_results_json)
                    VALUES ('reserved','job','日报','sales','alice','BACKFILL','QUEUED','[{"businessDate":"2026-12-12"}]')
                    """);
            var pending = CompletableFuture.supplyAsync(() -> assertThrows(WorkspaceApiException.class,
                    () -> store.insertJobRunStart(owner, "job", prepared, "MANUAL", false, null, day)));
            awaitJobLock(h, pending);
            h.commit();
            var conflict = pending.get(5, TimeUnit.SECONDS);
            assertEquals(409, conflict.status());
            assertEquals("JOB_DATE_IN_PROGRESS", conflict.code());
        }
        assertEquals(1, db.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_job_run").mapTo(int.class).one()).intValue());
        String runId = store.insertJobRunStart(owner, "job", prepared, "MANUAL", false, null, day.plusDays(1));
        var summary = WorkspaceJson.MAPPER.valueToTree(store.getJobRun(owner, runId));
        assertEquals("2026-12-13", summary.at("/taskResults/0/businessDate").asText());
        assertEquals("RUNNING", summary.at("/taskResults/0/status").asText());
        assertEquals("JOB_DATE_IN_PROGRESS", assertThrows(WorkspaceApiException.class,
                () -> store.insertJobRunStart(owner, "job", prepared, "RERUN", false, null, day.plusDays(1))).code());
        db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='CANCELLED' WHERE id='reserved'"));
        assertNotNull(store.insertJobRunStart(owner, "job", prepared, "RERUN", false, null, day));
    }

    @Test
    void rejectedDispatchRetainsItsDateAndFailsOnlyTheMatchingGitRelease()
    {
        for (String reason : List.of("release_changed", "dispatch_rejected")) {
            db.useTransaction(h -> {
                startRun(h, reason, 0, "release");
                h.execute("""
                        UPDATE ws_job_run SET trigger_type='BACKFILL',task_results_json='[{"businessDate":"2026-12-13"}]'
                        WHERE id=?
                        """, reason);
            });
            store.finishGitJobRun("sales", "job", reason, "other", reason);
            assertEquals("RUNNING", run(reason).get("status"));
            store.finishGitJobRun("sales", "job", reason, "release", reason);
            var failed = run(reason);
            assertEquals("FAILED", failed.get("status"));
            var task = WorkspaceJson.tryParse((String) failed.get("task_results_json")).get(0);
            assertEquals(reason, task.path("airflowState").asText());
            assertEquals("2026-12-13", task.path("businessDate").asText());
        }
    }

    @Test
    void lateProgressAndCompletionOnlyChangeTheirOwnRunWhenStartTimesTie()
    {
        db.useTransaction(h -> {
            startRun(h, "a", 0, null);
            startRun(h, "z", 0, null);
        });
        store.finishJobRun("sales", "job", "z", "SUCCEEDED", 42, List.of(), null);
        var summary = job();
        var finished = run("z");
        assertEquals("SUCCEEDED", summary.get("last_run_status"));
        assertEquals("SUCCEEDED", finished.get("status"));
        assertNotNull(finished.get("finished_at"));
        assertEquals(finished.get("finished_at"), summary.get("last_run_at"));

        store.updateJobRunProgress("sales", "job", "a", 60, List.of());
        assertEquals(60L, run("a").get("duration_ms"));
        assertEquals(summary, job());
        store.finishJobRun("sales", "job", "a", "FAILED", 80, List.of(), "timeout");
        assertEquals("FAILED", run("a").get("status"));
        assertEquals(summary, job());

        store.updateJobRunProgress("sales", "job", "z", 90, List.of());
        store.finishJobRun("sales", "job", "z", "FAILED", 100, List.of(), "replay");
        assertEquals(finished, run("z"));
        assertEquals(summary, job());
    }

    @Test
    void gitCompletionRequiresOriginalReleaseAndOnlyUpdatesLatestSummary()
    {
        db.useTransaction(h -> {
            startRun(h, "z", 0, "old");
            startRun(h, "a", 1, "new");
            h.execute("""
                    UPDATE ws_job_run SET task_results_json='[{"taskName":"one","error":"unknown"},{"taskName":"two"}]'
                    """);
        });
        var summary = job();
        var pending = run("a");
        assertThrows(IllegalArgumentException.class, () -> store.finishGitJobRun("sales", "job", "a", "new", "running"));
        store.finishGitJobRun("sales", "job", "a", "old", "failed");
        assertEquals(pending, run("a"));
        assertEquals(summary, job());
        store.finishGitJobRun("sales", "job", "z", "old", "failed");
        assertEquals("FAILED", run("z").get("status"));
        assertEquals(summary, job());

        store.finishGitJobRun("sales", "job", "a", "new", "success");
        var finished = run("a");
        assertEquals("SUCCEEDED", finished.get("status"));
        assertEquals("SUCCEEDED", job().get("last_run_status"));
        assertEquals(finished.get("finished_at"), job().get("last_run_at"));
        assertEquals(WorkspaceJson.tryParse("""
                [{"taskName":"one","status":"SUCCEEDED","airflowState":"success"},
                 {"taskName":"two","status":"SUCCEEDED","airflowState":"success"}]
                """), WorkspaceJson.tryParse((String) finished.get("task_results_json")));
        store.finishGitJobRun("sales", "job", "a", "new", "failed");
        assertEquals(finished, run("a"));
        assertEquals("SUCCEEDED", job().get("last_run_status"));
    }

    @Test
    void completionWaitingForConcurrentStartSeesTheCommittedRun() throws Exception
    {
        db.useTransaction(h -> startRun(h, "z", 0, null));
        try (var h = db.open()) {
            h.begin();
            h.createQuery("SELECT id FROM ws_job FOR UPDATE").mapTo(String.class).one();
            startRun(h, "a", 1, null);
            var completion = CompletableFuture.runAsync(() ->
                    store.finishJobRun("sales", "job", "z", "FAILED", 80, List.of(), "timeout"));
            awaitJobLock(h, completion);
            // The waiter must not hold the child row while waiting for its parent.
            h.createQuery("SELECT id FROM ws_job_run WHERE id='z' FOR UPDATE NOWAIT").mapTo(String.class).one();
            h.commit();
            completion.get(5, TimeUnit.SECONDS);
        }
        assertEquals("FAILED", run("z").get("status"));
        assertEquals("RUNNING", job().get("last_run_status"));
        assertEquals(run("a").get("started_at"), job().get("last_run_at"));
    }

    // Confirm actual contention, rather than relying on timing to stage a concurrent reservation.
    private static void awaitJobLock(Handle h, CompletableFuture<?> waiter) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!h.createQuery("""
                SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                """).mapTo(Boolean.class).one()) {
            assertTrue(System.nanoTime() < deadline && !waiter.isDone(), "Expected operation to wait for the job lock");
            Thread.sleep(10);
        }
    }

    private static void startRun(Handle h, String id, int offsetSeconds, String release)
    {
        h.execute("""
                INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,status,started_at,git_release_id)
                VALUES (?,'job','orders','sales','alice','RUNNING',TIMESTAMPTZ '2025-01-01 00:00:00+00' + ? * INTERVAL '1 second',?)
                """, id, offsetSeconds, release);
        h.execute("UPDATE ws_job SET last_run_status='RUNNING',last_run_at=(SELECT started_at FROM ws_job_run WHERE id=?)", id);
    }

    private Map<String, Object> job()
    {
        return db.withHandle(h -> h.createQuery("SELECT last_run_status,last_run_at,updated_at FROM ws_job").mapToMap().one());
    }

    private Map<String, Object> run(String id)
    {
        return db.withHandle(h -> h.createQuery("SELECT * FROM ws_job_run WHERE id=:id").bind("id", id).mapToMap().one());
    }
}
