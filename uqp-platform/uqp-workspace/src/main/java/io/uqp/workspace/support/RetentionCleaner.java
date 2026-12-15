package io.uqp.workspace.support;

import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Scheduled TTL retention cleaner for high-volume historical workspace tables.
 * Uses a PostgreSQL advisory lock so only one replica runs retention cleanup at a time.
 */
public final class RetentionCleaner
        implements AutoCloseable
{
    private static final Logger log = LoggerFactory.getLogger(RetentionCleaner.class);
    private static final long ADVISORY_LOCK_KEY = 0x555150575354544CL; // "UQPWSTTL"

    private final Jdbi jdbi;
    private final int retentionDays;
    private final int auditRetentionDays;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ws-retention-cleaner");
        t.setDaemon(true);
        return t;
    });

    public RetentionCleaner(Jdbi jdbi, int retentionDays, int auditRetentionDays)
    {
        this.jdbi = jdbi;
        this.retentionDays = Math.max(1, retentionDays);
        this.auditRetentionDays = Math.max(1, auditRetentionDays);
    }

    public void start()
    {
        scheduler.scheduleAtFixedRate(this::runOnceQuietly, 60, TimeUnit.HOURS.toSeconds(6), TimeUnit.SECONDS);
    }

    public Map<String, Integer> runOnce()
    {
        if (jdbi == null) {
            return Map.of();
        }
        Timestamp cutoff = Timestamp.from(Instant.now().minus(retentionDays, ChronoUnit.DAYS));
        Timestamp auditCutoff = Timestamp.from(Instant.now().minus(auditRetentionDays, ChronoUnit.DAYS));
        return jdbi.withHandle(h -> {
            Boolean locked = h.createQuery("SELECT pg_try_advisory_lock(:k)").bind("k", ADVISORY_LOCK_KEY).mapTo(Boolean.class).one();
            if (!Boolean.TRUE.equals(locked)) {
                return Map.of();
            }
            try {
                Map<String, Integer> deleted = new LinkedHashMap<>();
                deleted.put("ws_query_execution", deleteOlder(h, "ws_query_execution", "started_at", cutoff));
                deleted.put("ws_job_run", deleteOlder(h, "ws_job_run", "started_at", cutoff));
                deleted.put("ws_alert_event", deleteOlder(h, "ws_alert_event", "created_at", cutoff));
                deleted.put("ws_serving_invoke_log", deleteOlder(h, "ws_serving_invoke_log", "created_at", cutoff));
                deleted.put("ws_ai_usage_log", deleteOlder(h, "ws_ai_usage_log", "created_at", cutoff));
                deleted.put("ws_genie_message", deleteOlder(h, "ws_genie_message", "created_at", cutoff));
                deleted.put("ws_audit_log", deleteOlder(h, "ws_audit_log", "created_at", auditCutoff));
                int total = deleted.values().stream().mapToInt(Integer::intValue).sum();
                if (total > 0) {
                    log.info("Workspace TTL retention cleaner purged {} expired rows: {}", total, deleted);
                }
                return deleted;
            }
            finally {
                try {
                    h.execute("SELECT pg_advisory_unlock(?)", ADVISORY_LOCK_KEY);
                }
                catch (RuntimeException ignored) {
                }
            }
        });
    }

    private void runOnceQuietly()
    {
        try {
            runOnce();
        }
        catch (RuntimeException e) {
            log.warn("Workspace TTL retention cleanup warning: {}", e.getMessage());
        }
    }

    private static int deleteOlder(org.jdbi.v3.core.Handle h, String table, String col, Timestamp cutoff)
    {
        try {
            // Queued backfills and live executions may have been reserved before the cutoff.
            String guard = table.equals("ws_job_run") ? " AND status NOT IN ('QUEUED','RUNNING')" : "";
            return h.createUpdate("DELETE FROM " + table + " WHERE " + col + " < :cutoff" + guard)
                    .bind("cutoff", cutoff)
                    .execute();
        }
        catch (RuntimeException e) {
            log.warn("Retention delete failed for {}.{}: {}", table, col, e.getMessage());
            return 0;
        }
    }

    @Override
    public void close()
    {
        scheduler.shutdownNow();
    }
}
