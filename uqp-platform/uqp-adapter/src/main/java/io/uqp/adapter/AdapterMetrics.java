package io.uqp.adapter;

import com.sun.net.httpserver.HttpServer;
import io.prometheus.metrics.core.datapoints.CounterDataPoint;
import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.CounterWithCallback;
import io.prometheus.metrics.core.metrics.Gauge;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.exporter.httpserver.MetricsHandler;
import io.prometheus.metrics.instrumentation.jvm.JvmMemoryMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Per-instance metrics on a dedicated listener; its HTTP thread and registry are independent of query traffic. */
final class AdapterMetrics
{
    private final PrometheusRegistry registry = new PrometheusRegistry();
    final Gauge running = Gauge.builder().name("uqp_adapter_running_queries")
            .help("Queries currently executing inside the engine driver.").register(registry);
    final CounterDataPoint concurrencyRejections;
    final CounterDataPoint cacheRejections;
    private HttpServer http;

    AdapterMetrics(LongSupplier cachedBytes, long cacheLimit, LongSupplier auditDrops, LongSupplier receiptFailures, BooleanSupplier draining)
    {
        Counter rejected = Counter.builder().name("uqp_adapter_rejected_total")
                .help("Submissions rejected with ADAPTER_FULL.").labelNames("reason").register(registry);
        concurrencyRejections = rejected.labelValues("concurrency");
        cacheRejections = rejected.labelValues("result_cache");
        GaugeWithCallback.builder().name("uqp_adapter_cached_result_bytes")
                .help("Result bytes cached for unread rows and retryable pages.")
                .callback(cb -> cb.call(cachedBytes.getAsLong())).register(registry);
        GaugeWithCallback.builder().name("uqp_adapter_result_cache_max_bytes")
                .help("Cached result bytes at which new submissions are refused.")
                .callback(cb -> cb.call(cacheLimit)).register(registry);
        GaugeWithCallback.builder().name("uqp_adapter_draining")
                .help("One while the instance drains its queries.")
                .callback(cb -> cb.call(draining.getAsBoolean() ? 1 : 0)).register(registry);
        CounterWithCallback.builder().name("uqp_audit_dropped_total").labelNames("source")
                .help("Audit records dropped before or during Kafka delivery.")
                .callback(cb -> cb.call(auditDrops.getAsLong(), "adapter")).register(registry);
        CounterWithCallback.builder().name("uqp_usage_receipt_failed_total")
                .help("Usage receipt copies that could not be delivered to the archive landing service.")
                .callback(cb -> cb.call(receiptFailures.getAsLong())).register(registry);
        JvmMemoryMetrics.builder().register(registry);
    }

    int start(int port)
            throws IOException
    {
        http = HttpServer.create(new InetSocketAddress(port), 0);
        http.createContext("/metrics", new MetricsHandler(registry));
        http.start();
        return http.getAddress().getPort();
    }

    void close()
    {
        if (http != null) {
            http.stop(1);
        }
    }
}
