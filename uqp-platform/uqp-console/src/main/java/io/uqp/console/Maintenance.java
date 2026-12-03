package io.uqp.console;

import io.uqp.console.db.Sql;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * The console's maintenance task (LLD 6.1): every 5 minutes one replica, holding a PostgreSQL advisory lock, deletes in
 * small batches the expired rows of {@code uqp_token_map} (a person's token mapping the gateway wrote and no longer
 * accepts) and the {@code query_history} rows older than 7 h 50 min. trino-gateway's own cleanup (8 h retention, one
 * unbounded DELETE per gateway every 2 hours) then finds nothing left, so many gateways never contend on a large delete.
 */
public final class Maintenance
{
    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);
    private static final String LOCK = "uqp-console-maintenance";
    static final int BATCH = 2000;
    /** A little less than the gateways' queryHistoryHoursRetention of 8 hours (LLD 1.2). */
    static final Duration QUERY_HISTORY_KEPT = Duration.ofHours(7).plusMinutes(50);

    /** What one run deleted. */
    record Cleaned(int tokenMappings, int queryHistory) {}

    private Maintenance() {}

    /**
     * @param seedDemo the local demo deployment also registers the local Trino cluster once trino-gateway has created
     * its backend table (it may start after the console)
     */
    public static ScheduledExecutorService start(Jdbi jdbi, boolean seedDemo)
    {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("uqp-maintenance").factory());
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                if (seedDemo) {
                    SchemaMigration.registerDemoTrino(jdbi);
                }
                Cleaned cleaned = clean(jdbi, Instant.now());
                if (cleaned.tokenMappings() > 0 || cleaned.queryHistory() > 0) {
                    log.info("Deleted {} expired person-token mappings and {} query_history rows older than {}",
                            cleaned.tokenMappings(), cleaned.queryHistory(), QUERY_HISTORY_KEPT);
                }
            }
            catch (RuntimeException e) {
                log.warn("Maintenance run failed; will retry in 5 minutes: {}", e.toString());
            }
        }, 1, 5, TimeUnit.MINUTES);
        return scheduler;
    }

    /** Deletes expired token mappings and old query history when this replica gets the lock. */
    static Cleaned clean(Jdbi jdbi, Instant now)
    {
        return jdbi.withHandle(h -> {
            Boolean locked = h.createQuery("SELECT pg_try_advisory_lock(hashtext(:name))").bind("name", LOCK).mapTo(Boolean.class).one();
            if (!Boolean.TRUE.equals(locked)) {
                return new Cleaned(0, 0);
            }
            try {
                // An hour past expiry: the gateway answers TOKEN_EXPIRED until then, after that SSO decides again.
                int tokens = inBatches(() -> h.createUpdate(
                                "DELETE FROM uqp_token_map WHERE ctid IN ("
                                        + "SELECT ctid FROM uqp_token_map WHERE valid_until < (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '1 hour' LIMIT " + BATCH + ")")
                        .execute());
                // trino-gateway creates query_history (created = epoch milliseconds) on its first start.
                int history = Sql.tableExists(h, "query_history")
                        ? inBatches(() -> h.createUpdate(
                                        "DELETE FROM query_history WHERE ctid IN ("
                                                + "SELECT ctid FROM query_history WHERE created < :cutoff LIMIT " + BATCH + ")")
                                .bind("cutoff", queryHistoryCutoff(now))
                                .execute())
                        : 0;
                return new Cleaned(tokens, history);
            }
            finally {
                release(h);
            }
        });
    }

    /** query_history rows created before this epoch millisecond are deleted. */
    static long queryHistoryCutoff(Instant now)
    {
        return now.minus(QUERY_HISTORY_KEPT).toEpochMilli();
    }

    /** Runs a batch delete until a batch removes fewer than {@link #BATCH} rows; returns the total. */
    static int inBatches(IntSupplier batch)
    {
        int total = 0;
        int n;
        do {
            n = batch.getAsInt();
            total += n;
        }
        while (n >= BATCH);
        return total;
    }

    private static void release(Handle h)
    {
        h.createQuery("SELECT pg_advisory_unlock(hashtext(:name))").bind("name", LOCK).mapTo(Boolean.class).findOne();
    }
}
