package io.uqp.workspace.support;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.IntSupplier;

/**
 * Real Prometheus metrics registry for {@code uqp-workspace}.
 * Exports HTTP, SQL/Cache, Airflow, Jupyter, Spark ETL, HikariCP, active execution sessions, and JVM metrics.
 */
public final class WorkspaceMetrics
{
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final PrometheusRegistry registry = new PrometheusRegistry();
    private final Counter httpRequests;
    private final Counter httpErrors;
    private final Histogram httpDuration;
    private final Counter sqlExecutions;
    private final Histogram sqlDuration;
    private final Counter resultCacheLookups;
    private final Counter backendOps;
    private final Histogram backendDuration;
    private final Counter securityBlocks;

    public WorkspaceMetrics(HikariDataSource dataSource, IntSupplier activeSessionsSupplier)
    {
        JvmMetrics.builder().register(registry);

        this.httpRequests = Counter.builder()
                .name("uqp_workspace_http_requests_total")
                .help("Total HTTP requests handled by uqp-workspace")
                .labelNames("method", "status_class")
                .register(registry);
        this.httpErrors = Counter.builder()
                .name("uqp_workspace_errors_total")
                .help("Total 4xx/5xx responses returned by uqp-workspace")
                .register(registry);
        this.httpDuration = Histogram.builder()
                .name("uqp_workspace_http_duration_seconds")
                .help("HTTP request duration in seconds")
                .labelNames("method")
                .classicUpperBounds(0.01, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 15, 30)
                .register(registry);
        this.sqlExecutions = Counter.builder()
                .name("uqp_workspace_sql_executions_total")
                .help("Total Trino SQL executions initiated from uqp-workspace")
                .labelNames("status")
                .register(registry);
        this.sqlDuration = Histogram.builder()
                .name("uqp_workspace_sql_duration_seconds")
                .help("SQL execution duration in seconds")
                .classicUpperBounds(0.1, 0.5, 1, 3, 10, 30, 60, 180)
                .register(registry);
        this.resultCacheLookups = Counter.builder()
                .name("uqp_workspace_result_cache_total")
                .help("Permission-aware SQL result cache hits and misses")
                .labelNames("outcome")
                .register(registry);
        this.backendOps = Counter.builder()
                .name("uqp_workspace_backend_ops_total")
                .help("Operations against external execution backends (airflow, jupyter, spark)")
                .labelNames("backend", "outcome")
                .register(registry);
        this.backendDuration = Histogram.builder()
                .name("uqp_workspace_backend_duration_seconds")
                .help("External backend operation latency in seconds")
                .labelNames("backend")
                .classicUpperBounds(0.1, 0.5, 1, 5, 15, 30, 60, 180)
                .register(registry);
        this.securityBlocks = Counter.builder()
                .name("uqp_workspace_security_blocks_total")
                .help("Requests blocked by security controls (csrf, rate_limit, ssrf, rbac)")
                .labelNames("control")
                .register(registry);

        // Pre-initialize key labeled counters so every replica exposes complete Prometheus families from boot
        this.resultCacheLookups.initLabelValues("hit");
        this.resultCacheLookups.initLabelValues("miss");
        this.securityBlocks.initLabelValues("csrf");
        this.securityBlocks.initLabelValues("rate_limit");
        this.securityBlocks.initLabelValues("ssrf");
        this.securityBlocks.initLabelValues("rbac");
        this.backendOps.initLabelValues("airflow", "success");
        this.backendOps.initLabelValues("jupyter", "success");
        this.backendOps.initLabelValues("spark", "success");

        if (activeSessionsSupplier != null) {
            GaugeWithCallback.builder()
                    .name("uqp_workspace_active_sessions")
                    .help("Currently tracked SQL execution sessions on this replica")
                    .callback(cb -> cb.call(activeSessionsSupplier.getAsInt()))
                    .register(registry);
        }
        if (dataSource != null) {
            GaugeWithCallback.builder()
                    .name("uqp_workspace_db_pool_connections")
                    .help("HikariCP connection pool state")
                    .labelNames("state")
                    .callback(cb -> {
                        HikariPoolMXBean mx = dataSource.getHikariPoolMXBean();
                        if (mx != null) {
                            cb.call(mx.getActiveConnections(), "active");
                            cb.call(mx.getIdleConnections(), "idle");
                            cb.call(mx.getThreadsAwaitingConnection(), "awaiting");
                        }
                    })
                    .register(registry);
        }
    }

    public void recordHttp(String method, int status, long durationMs)
    {
        String statusClass = (status / 100) + "xx";
        httpRequests.labelValues(method, statusClass).inc();
        if (status >= 400) {
            httpErrors.inc();
        }
        httpDuration.labelValues(method).observe(durationMs / 1000.0);
    }

    public void recordSql(String status, long durationMs)
    {
        sqlExecutions.labelValues(status).inc();
        sqlDuration.observe(durationMs / 1000.0);
    }

    public void recordResultCache(boolean hit)
    {
        resultCacheLookups.labelValues(hit ? "hit" : "miss").inc();
    }

    public void recordBackend(String backend, String outcome, long durationMs)
    {
        backendOps.labelValues(backend, outcome).inc();
        backendDuration.labelValues(backend).observe(durationMs / 1000.0);
    }

    public void recordSecurityBlock(String control)
    {
        securityBlocks.labelValues(control).inc();
    }

    public String renderPrometheus()
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            new PrometheusTextFormatWriter(false).write(out, registry.scrape());
        }
        catch (IOException e) {
            return "# metrics render error\n";
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
