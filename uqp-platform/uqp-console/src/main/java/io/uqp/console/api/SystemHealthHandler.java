package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.db.Rows;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import org.jdbi.v3.core.Jdbi;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * Live runtime health probe endpoint ({@code GET /api/v1/system/health}) replacing static UI health cards.
 * Never touches {@code jdbi} or the network during route registration.
 */
public final class SystemHealthHandler
{
    private final Jdbi jdbi;
    private final GatewayClient gateway;
    private final int reloadSeconds;
    private final ZoneOffset dayOffset;

    public SystemHealthHandler(Jdbi jdbi, GatewayClient gateway, int reloadSeconds, ZoneOffset dayOffset)
    {
        this.jdbi = jdbi;
        this.gateway = gateway;
        this.reloadSeconds = reloadSeconds;
        this.dayOffset = dayOffset;
    }

    public void register(Router router)
    {
        router.get("/api/v1/system/health", PLATFORM_ADMIN, this::health);
    }

    private Object health(Request req)
    {
        Map<String, Object> pg = probePostgres();
        Map<String, Object> gw = probeGateway();
        Map<String, Object> approvals = probeApprovals();

        boolean pgUp = "UP".equals(pg.get("status"));
        String gwStatus = String.valueOf(gw.get("status"));
        String overall = pgUp && "UP".equals(gwStatus) ? "UP" : (pgUp || !"DOWN".equals(gwStatus) ? "DEGRADED" : "DOWN");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", overall);
        out.put("checkedAt", Instant.now());
        out.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000L);
        out.put("reloadSeconds", reloadSeconds);
        out.put("dayOffset", ZoneOffset.UTC.equals(dayOffset) ? "+00:00" : dayOffset.getId());
        out.put("zeroK8sRbac", true);
        out.put("postgres", pg);
        out.put("gateway", gw);
        out.put("approvals", approvals);
        return out;
    }

    private Map<String, Object> probePostgres()
    {
        Map<String, Object> pg = new LinkedHashMap<>();
        if (jdbi == null) {
            pg.put("status", "DOWN");
            pg.put("error", "未配置数据库");
            return pg;
        }
        long start = System.nanoTime();
        try {
            jdbi.useHandle(h -> h.createQuery("SELECT 1").mapTo(Integer.class).one());
            pg.put("status", "UP");
            pg.put("latencyMs", elapsedMs(start));
        }
        catch (RuntimeException e) {
            pg.put("status", "DOWN");
            pg.put("latencyMs", elapsedMs(start));
            pg.put("error", "数据库连接异常（" + e.getClass().getSimpleName() + "）");
        }
        return pg;
    }

    private Map<String, Object> probeGateway()
    {
        Map<String, Object> gw = new LinkedHashMap<>();
        if (gateway == null) {
            gw.put("status", "DOWN");
            gw.put("error", "未配置分析网关地址");
            return gw;
        }
        long start = System.nanoTime();
        try {
            GatewayClient.Result result = gateway.get("/uqp/readyz");
            long latencyMs = elapsedMs(start);
            gw.put("latencyMs", latencyMs);
            gw.put("httpStatus", result.status());
            JsonNode json = result.json();
            boolean ready = json != null && json.path("ready").asBoolean(result.ok());
            gw.put("status", result.ok() && ready ? "UP" : "DEGRADED");
            if (json != null && json.isObject()) {
                gw.put("ready", ready);
                if (json.has("keysReady")) {
                    gw.put("keysReady", json.path("keysReady").asBoolean());
                }
                if (json.has("configReady")) {
                    gw.put("configReady", json.path("configReady").asBoolean());
                }
                if (json.has("configAgeSeconds")) {
                    gw.put("configAgeSeconds", json.path("configAgeSeconds").asLong());
                }
            }
        }
        catch (Exception e) {
            gw.put("status", "DOWN");
            gw.put("latencyMs", elapsedMs(start));
            gw.put("error", "分析网关探测异常（" + e.getClass().getSimpleName() + "）");
        }
        return gw;
    }

    private Map<String, Object> probeApprovals()
    {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("pending", 0L);
        counts.put("deliveryPending", 0L);
        if (jdbi == null) {
            return counts;
        }
        try {
            Map<String, Object> row = jdbi.withHandle(h -> h.createQuery("""
                    SELECT
                      COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending_cnt,
                      COALESCE(SUM(CASE WHEN status = 'DELIVERY_PENDING' THEN 1 ELSE 0 END), 0) AS delivery_cnt
                    FROM uqp_approval_request
                    WHERE status IN ('PENDING', 'DELIVERY_PENDING')
                    """).mapToMap().one());
            Long p = Rows.longOrNull(row.get("pending_cnt"));
            Long d = Rows.longOrNull(row.get("delivery_cnt"));
            counts.put("pending", p == null ? 0L : p);
            counts.put("deliveryPending", d == null ? 0L : d);
        }
        catch (RuntimeException ignored) {
            // Leave zeroes when DB is degraded; postgres probe reports DB error explicitly.
        }
        return counts;
    }

    private static long elapsedMs(long startNanos)
    {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
