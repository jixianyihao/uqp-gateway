package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceJson;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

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
            // Wait for PostgreSQL to confirm contention before committing the newer start.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!h.createQuery("""
                    SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """).mapTo(Boolean.class).one()) {
                assertTrue(System.nanoTime() < deadline && !completion.isDone(), "Expected completion to wait for the job lock");
                Thread.sleep(10);
            }
            // The waiter must not hold the child row while waiting for its parent.
            h.createQuery("SELECT id FROM ws_job_run WHERE id='z' FOR UPDATE NOWAIT").mapTo(String.class).one();
            h.commit();
            completion.get(5, TimeUnit.SECONDS);
        }
        assertEquals("FAILED", run("z").get("status"));
        assertEquals("RUNNING", job().get("last_run_status"));
        assertEquals(run("a").get("started_at"), job().get("last_run_at"));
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
