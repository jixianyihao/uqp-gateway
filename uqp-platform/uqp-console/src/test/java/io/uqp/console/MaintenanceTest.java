package io.uqp.console;

import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLD 6.1: expired person-token mappings and query history older than 7 h 50 min are deleted in batches of 2000 until a
 * batch comes back short.
 */
class MaintenanceTest
{
    @Test
    void queryHistoryIsTrimmedBeforeTheGatewaysOwnEightHourCleanup()
    {
        Instant now = Instant.parse("2026-12-01T12:00:00Z");
        assertEquals(Instant.parse("2026-12-01T04:10:00Z").toEpochMilli(), Maintenance.queryHistoryCutoff(now),
                "query_history.created is epoch milliseconds");
        assertTrue(Maintenance.QUERY_HISTORY_KEPT.compareTo(Duration.ofHours(8)) < 0, "the console's batches run before trino-gateway's own delete");
    }

    private static int run(Integer... batches)
    {
        Deque<Integer> left = new ArrayDeque<>(List.of(batches));
        int total = Maintenance.inBatches(() -> {
            assertTrue(!left.isEmpty(), "asked for more batches than needed");
            return left.poll();
        });
        assertTrue(left.isEmpty(), "stopped too early");
        return total;
    }

    @Test
    void deletesUntilABatchIsShort()
    {
        assertEquals(0, run(0));
        assertEquals(17, run(17));
        assertEquals(Maintenance.BATCH * 2 + 5, run(Maintenance.BATCH, Maintenance.BATCH, 5));
        assertEquals(Maintenance.BATCH, run(Maintenance.BATCH, 0));
    }

    /** On a migrated database in a real PostgreSQL 15 (only with UQP_TEST_PG_URL, see {@link TestPostgres}). */
    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_TEST_PG_URL", matches = ".+")
    void onlyTheReplicaHoldingTheLockDeletesWhatIsOld()
            throws Exception
    {
        try (TestPostgres pg = new TestPostgres()) {
            PGSimpleDataSource db = pg.newDatabase();
            SchemaMigration.migrate(db, TestPostgres.newCrypto(), false);
            Jdbi jdbi = Jdbi.create(db);
            Instant now = Instant.now();
            assertEquals(new Maintenance.Cleaned(0, 0), Maintenance.clean(jdbi, now), "trino-gateway has not created query_history yet");

            long cutoff = Maintenance.queryHistoryCutoff(now);
            jdbi.useHandle(h -> {
                h.execute("CREATE TABLE query_history (query_id VARCHAR(256) PRIMARY KEY, created BIGINT)");
                h.createUpdate("INSERT INTO query_history VALUES ('old', :before), ('recent', :after)")
                        .bind("before", cutoff - 1)
                        .bind("after", cutoff + 1)
                        .execute();
                // expired two hours ago; expired half an hour ago (the gateway still answers TOKEN_EXPIRED); valid
                h.execute("INSERT INTO uqp_token_map VALUES (REPEAT('a', 64), 'zhang', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '9 hours', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '2 hours')");
                h.execute("INSERT INTO uqp_token_map VALUES (REPEAT('b', 64), 'zhang', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '8 hours', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '30 minutes')");
                h.execute("INSERT INTO uqp_token_map VALUES (REPEAT('c', 64), 'li', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + INTERVAL '1 hour')");
            });

            try (Handle other = jdbi.open()) {
                assertEquals(Boolean.TRUE, other.createQuery("SELECT pg_try_advisory_lock(hashtext('uqp-console-maintenance'))").mapTo(Boolean.class).one());
                assertEquals(new Maintenance.Cleaned(0, 0), Maintenance.clean(jdbi, now), "another replica is cleaning");
                other.createQuery("SELECT pg_advisory_unlock(hashtext('uqp-console-maintenance'))").mapTo(Boolean.class).one();
            }
            assertEquals(new Maintenance.Cleaned(1, 1), Maintenance.clean(jdbi, now));
            assertEquals(List.of("b", "c"), jdbi.withHandle(h -> h.createQuery("SELECT LEFT(token_hash, 1) FROM uqp_token_map ORDER BY token_hash").mapTo(String.class).list()));
            assertEquals(List.of("recent"), jdbi.withHandle(h -> h.createQuery("SELECT query_id FROM query_history").mapTo(String.class).list()));
        }
    }
}
