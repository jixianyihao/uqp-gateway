package io.uqp.console;

import io.uqp.console.db.Rows;
import org.jdbi.v3.core.Jdbi;

import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe Prometheus metrics for {@code uqp-console} ({@code GET /metrics}) with zero external client library.
 */
public final class ConsoleMetrics
{
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private record DbSnapshot(Jdbi jdbi, long expiresAtNanos, int dbReady, long pendingApprovals, long deliveryPendingApprovals) {}

    private static final long DB_PROBE_CACHE_TTL_NS = TimeUnit.SECONDS.toNanos(5);

    private final Map<String, LongAdder> httpRequests = new ConcurrentHashMap<>();
    private final LongAdder loginRateLimited = new LongAdder();
    private final AtomicReference<DbSnapshot> cachedDb = new AtomicReference<>();

    public void recordHttp(int statusCode)
    {
        String cls = switch (statusCode / 100) {
            case 2 -> "2xx";
            case 3 -> "3xx";
            case 4 -> "4xx";
            case 5 -> "5xx";
            default -> "other";
        };
        httpRequests.computeIfAbsent(cls, _ -> new LongAdder()).increment();
    }

    public void recordLoginRateLimited()
    {
        loginRateLimited.increment();
    }

    public long loginRateLimitedCount()
    {
        return loginRateLimited.sum();
    }

    public String renderPrometheus(Jdbi jdbi)
    {
        int dbReady = 0;
        long pendingApprovals = 0;
        long deliveryPendingApprovals = 0;
        if (jdbi != null) {
            long nowNs = System.nanoTime();
            DbSnapshot snap = cachedDb.get();
            if (snap != null && snap.jdbi() == jdbi && nowNs < snap.expiresAtNanos()) {
                dbReady = snap.dbReady();
                pendingApprovals = snap.pendingApprovals();
                deliveryPendingApprovals = snap.deliveryPendingApprovals();
            }
            else {
                try {
                    Map<String, Object> row = jdbi.withHandle(h -> {
                        h.createQuery("SELECT 1").mapTo(Integer.class).one();
                        return h.createQuery("""
                                SELECT
                                  COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending_cnt,
                                  COALESCE(SUM(CASE WHEN status = 'DELIVERY_PENDING' THEN 1 ELSE 0 END), 0) AS delivery_cnt
                                FROM uqp_approval_request
                                WHERE status IN ('PENDING', 'DELIVERY_PENDING')
                                """).mapToMap().one();
                    });
                    dbReady = 1;
                    Long p = Rows.longOrNull(row.get("pending_cnt"));
                    Long d = Rows.longOrNull(row.get("delivery_cnt"));
                    pendingApprovals = p == null ? 0 : p;
                    deliveryPendingApprovals = d == null ? 0 : d;
                }
                catch (RuntimeException ignored) {
                    // Keep scraping alive when PostgreSQL is unavailable so uqp_console_db_ready=0 alerts fire.
                }
                cachedDb.set(new DbSnapshot(jdbi, System.nanoTime() + DB_PROBE_CACHE_TTL_NS, dbReady, pendingApprovals, deliveryPendingApprovals));
            }
        }
        double uptimeSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0;

        StringBuilder sb = new StringBuilder(512);
        sb.append("# HELP uqp_console_http_requests_total Total HTTP requests handled by uqp-console by status class.\n");
        sb.append("# TYPE uqp_console_http_requests_total counter\n");
        for (String cls : new String[] {"2xx", "3xx", "4xx", "5xx"}) {
            LongAdder adder = httpRequests.get(cls);
            sb.append("uqp_console_http_requests_total{status_class=\"").append(cls).append("\"} ")
                    .append(adder == null ? 0 : adder.sum()).append('\n');
        }
        sb.append("# HELP uqp_console_login_rate_limited_total Total console login requests rejected by per-IP rate limiting.\n");
        sb.append("# TYPE uqp_console_login_rate_limited_total counter\n");
        sb.append("uqp_console_login_rate_limited_total ").append(loginRateLimited.sum()).append('\n');

        sb.append("# HELP uqp_console_db_ready Whether uqp-console can query its PostgreSQL state database (1=ready, 0=down).\n");
        sb.append("# TYPE uqp_console_db_ready gauge\n");
        sb.append("uqp_console_db_ready ").append(dbReady).append('\n');

        sb.append("# HELP uqp_console_approvals_pending Number of governance approvals waiting for platform review.\n");
        sb.append("# TYPE uqp_console_approvals_pending gauge\n");
        sb.append("uqp_console_approvals_pending ").append(pendingApprovals).append('\n');

        sb.append("# HELP uqp_console_approvals_delivery_pending Number of approved requests waiting for Helm/GitOps delivery.\n");
        sb.append("# TYPE uqp_console_approvals_delivery_pending gauge\n");
        sb.append("uqp_console_approvals_delivery_pending ").append(deliveryPendingApprovals).append('\n');

        sb.append("# HELP uqp_console_uptime_seconds JVM uptime in seconds.\n");
        sb.append("# TYPE uqp_console_uptime_seconds gauge\n");
        sb.append(String.format(java.util.Locale.ROOT, "uqp_console_uptime_seconds %.3f\n", uptimeSec));
        return sb.toString();
    }
}
