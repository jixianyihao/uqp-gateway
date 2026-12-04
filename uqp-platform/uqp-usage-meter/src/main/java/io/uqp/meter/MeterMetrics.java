package io.uqp.meter;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

import java.time.Clock;
import java.util.List;

import static java.util.Objects.requireNonNull;

/** Meter metrics (LLD §9.1) and JVM metrics, on the Prometheus Java client. Labels are fixed enums. */
final class MeterMetrics
{
    static final String OK = "ok";
    static final String DUPLICATE = "duplicate";
    static final String SKIPPED = "skipped";
    static final String STALE = "stale";
    static final String PARSE_ERROR = "parse_error";
    static final String REDIS_ERROR = "redis_error";
    static final String METER_FALLBACK = "meter_fallback";

    private static final List<String> METERS = List.of(MeterEvent.CPU, MeterEvent.SPARK, MeterEvent.NONE);
    private static final List<String> RESULTS = List.of(OK, DUPLICATE, SKIPPED, STALE, PARSE_ERROR, REDIS_ERROR);

    /** What /metrics serves. */
    final PrometheusRegistry registry = new PrometheusRegistry();
    final Counter processed = Counter.builder()
            .name("uqp_usage_meter_processed_total")
            .help("Completion records handled, by meter and result.")
            .labelNames("meter", "result")
            .register(registry);
    final Counter redisRetries = Counter.builder()
            .name("uqp_usage_meter_redis_retries_total")
            .help("Times a batch was rewound because Redis was unavailable.")
            .register(registry);
    final Counter slotsReleased = Counter.builder()
            .name("uqp_slot_released_total")
            .help("Concurrency slots released, by trigger.")
            .labelNames("trigger")
            .register(registry);

    private final Clock clock;
    private volatile long pendingEventMs = -1;

    MeterMetrics(Clock clock)
    {
        this.clock = requireNonNull(clock, "clock is null");
        // Every series is exported from the start, at 0.
        for (String meter : METERS) {
            for (String result : RESULTS) {
                processed.initLabelValues(meter, result);
            }
        }
        slotsReleased.initLabelValues(METER_FALLBACK);
        // Read at scrape time: the age grows while a record waits for Redis.
        GaugeWithCallback.builder()
                .name("uqp_usage_meter_lag_seconds")
                .help("Age in seconds of the last completion record observed by this consumer. Zero before the first record or after an empty poll.")
                .callback(callback -> callback.call(lagSeconds()))
                .register(registry);
        JvmMetrics.builder().register(registry);
    }

    void count(String meter, String result)
    {
        processed.labelValues(meter, result).inc();
    }

    void redisRetry()
    {
        redisRetries.inc();
    }

    void slotReleased()
    {
        slotsReleased.labelValues(METER_FALLBACK).inc();
    }

    /** The record being applied was produced at this time. */
    void applying(long eventEpochMs)
    {
        pendingEventMs = eventEpochMs;
    }

    /** An empty poll does not establish the position of the consumer group relative to the broker. */
    void emptyPoll()
    {
        pendingEventMs = -1;
    }

    /** Age since Kafka produced the last record observed, also while it waits for Redis. */
    double lagSeconds()
    {
        long pending = pendingEventMs;
        return pending < 0 ? 0 : Math.max(0, clock.millis() - pending) / 1000.0;
    }
}
