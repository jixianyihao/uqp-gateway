package io.uqp.meter;

import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.exceptions.JedisException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;

/**
 * Consumes completion records and applies them to Redis. An offset is committed only after its record
 * is applied; while Redis is unavailable the batch is rewound and retried with back-off (LLD §3.4).
 */
final class MeterLoop
{
    private static final Logger log = LoggerFactory.getLogger(MeterLoop.class);

    static final Duration POLL_TIMEOUT = Duration.ofMillis(500);
    /** A batch stops early after this long, so polls keep coming (group membership, liveness). */
    static final long BATCH_BUDGET_MS = 30_000;
    static final long MAX_BACKOFF_MS = 30_000;
    /** /livez fails when no poll has completed for this long. */
    static final long MAX_POLL_GAP_MS = 120_000;
    static final long READINESS_INTERVAL_MS = 10_000;
    // Leave room for a processing batch and the Redis retry back-off between checks.
    static final long READINESS_MAX_AGE_MS = 90_000;
    static final Duration OFFSET_FETCH_TIMEOUT = Duration.ofSeconds(2);
    static final Duration COMMIT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration SHUTDOWN_COMMIT_TIMEOUT = Duration.ofSeconds(5);

    record Readiness(boolean kafkaReady, boolean redisReady, long checkedAtMs)
    {
        boolean ready()
        {
            return kafkaReady && redisReady;
        }
    }

    private static final Readiness NOT_READY = new Readiness(false, false, 0);

    private final Consumer<String, String> consumer;
    private final UsageStore store;
    private final MeterMetrics metrics;
    private final ZoneOffset dayOffset;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile long lastPollMs;
    private volatile boolean dead;
    private volatile Readiness lastCheck = NOT_READY;

    MeterLoop(Consumer<String, String> consumer, UsageStore store, MeterMetrics metrics, ZoneOffset dayOffset, Clock clock)
    {
        this.consumer = requireNonNull(consumer, "consumer is null");
        this.store = requireNonNull(store, "store is null");
        this.metrics = requireNonNull(metrics, "metrics is null");
        this.dayOffset = requireNonNull(dayOffset, "dayOffset is null");
        this.clock = requireNonNull(clock, "clock is null");
        this.lastPollMs = clock.millis();
    }

    /** Runs until {@link #stop()}. Anything it throws means the loop is dead and the process should exit. */
    void run(Collection<String> topics)
    {
        Set<TopicPartition> probePartitions = topics.stream()
                .map(topic -> new TopicPartition(topic, 0))
                .collect(Collectors.toUnmodifiableSet());
        consumer.subscribe(topics);
        long backoffMs = 0;
        try {
            while (running.get()) {
                boolean applied = pollOnce();
                if (!running.get()) {
                    break;
                }
                checkReadiness(probePartitions);
                if (applied) {
                    backoffMs = 0;
                }
                else {
                    backoffMs = Math.min(MAX_BACKOFF_MS, Math.max(1_000, backoffMs * 2));
                    pause(backoffMs);
                }
            }
        }
        catch (WakeupException e) {
            if (running.get()) {
                throw e;
            }
        }
    }

    void stop()
    {
        running.set(false);
        try {
            consumer.wakeup();
        }
        catch (RuntimeException e) {
            // already closed
        }
    }

    void markDead()
    {
        dead = true;
    }

    boolean live()
    {
        return !dead && lastPollAgeMs() <= MAX_POLL_GAP_MS;
    }

    long lastPollAgeMs()
    {
        return clock.millis() - lastPollMs;
    }

    /** The HTTP thread only reads this snapshot. Dependency checks run on the consumer thread. */
    Readiness readiness()
    {
        Readiness result = lastCheck;
        return running.get() && live() && clock.millis() - result.checkedAtMs() <= READINESS_MAX_AGE_MS ? result : NOT_READY;
    }

    void checkReadiness(Set<TopicPartition> probePartitions)
    {
        if (lastCheck != NOT_READY && clock.millis() - lastCheck.checkedAtMs() < READINESS_INTERVAL_MS) {
            return;
        }
        boolean kafkaReady = false;
        try {
            ConsumerGroupMetadata group = consumer.groupMetadata();
            if (group.generationId() >= 0 && !group.memberId().isEmpty() && !probePartitions.isEmpty()) {
                // OffsetFetch asks our coordinator even on a standby with no assigned partitions.
                // A successful response with no committed offsets is normal for a new group.
                consumer.committed(probePartitions, OFFSET_FETCH_TIMEOUT);
                kafkaReady = true;
            }
        }
        catch (WakeupException | InterruptException e) {
            throw e;
        }
        catch (KafkaException ignored) {
            // The next probe can recover without changing the consumer's position or exposing its configuration.
        }
        lastCheck = new Readiness(kafkaReady, store.reachable(), clock.millis());
    }

    /**
     * Polls once and applies the records. Returns false when Redis was unavailable: the offsets of the
     * applied records are committed and the rest is rewound, to be fetched again after a back-off.
     */
    boolean pollOnce()
    {
        ConsumerRecords<String, String> records = consumer.poll(POLL_TIMEOUT);
        lastPollMs = clock.millis();
        if (records.isEmpty()) {
            if (!consumer.assignment().isEmpty()) {
                metrics.emptyPoll();
            }
            return true;
        }
        long deadline = lastPollMs + BATCH_BUDGET_MS;
        Map<TopicPartition, OffsetAndMetadata> applied = new HashMap<>();
        boolean redisUp = true;
        for (TopicPartition tp : records.partitions()) {
            List<ConsumerRecord<String, String>> list = records.records(tp);
            int next = 0;
            while (running.get() && redisUp && next < list.size() && clock.millis() < deadline) {
                ConsumerRecord<String, String> rec = list.get(next);
                redisUp = apply(rec);
                if (redisUp) {
                    applied.put(tp, new OffsetAndMetadata(rec.offset() + 1));
                    next++;
                }
            }
            if (next < list.size()) {
                consumer.seek(tp, list.get(next).offset());
            }
        }
        commit(applied);
        return redisUp;
    }

    // Returns false only when Redis is unavailable and the record must be retried later.
    private boolean apply(ConsumerRecord<String, String> rec)
    {
        Instant now = clock.instant();
        Instant produced = rec.timestamp() > 0 ? Instant.ofEpochMilli(rec.timestamp()) : now;
        metrics.applying(produced.toEpochMilli());
        MeterEvent e;
        try {
            e = MeterEvent.parse(rec.value(), produced);
        }
        catch (MeterEvent.FormatException ex) {
            metrics.count(MeterEvent.NONE, MeterMetrics.PARSE_ERROR);
            log.warn("Skipping malformed record {}-{}@{}: {}", rec.topic(), rec.partition(), rec.offset(), ex.getMessage());
            return true;
        }
        if (!e.analytic()) {
            metrics.count(e.meter(), MeterMetrics.SKIPPED);
            return true;
        }
        LocalDate day = UsageStore.usageDay(e.endTime(), now, dayOffset);
        if (day == null) {
            metrics.count(e.meter(), MeterMetrics.STALE);
            log.debug("Skipping query {} that ended {}, before the quota window", e.queryId(), e.endTime());
            return true;
        }
        UsageStore.Result result;
        try {
            result = store.apply(e, day, UsageStore.expireAt(day, dayOffset));
        }
        catch (JedisException ex) {
            if (UsageStore.isRetryable(ex)) {
                metrics.redisRetry();
                log.warn("Redis unavailable while applying query {}; will retry: {}", e.queryId(), ex.toString());
                return false;
            }
            metrics.count(e.meter(), MeterMetrics.REDIS_ERROR);
            log.error("Dropping usage of query {} after a Redis data error: {}", e.queryId(), ex.getMessage());
            return true;
        }
        metrics.count(e.meter(), switch (result.status()) {
            case METERED -> MeterMetrics.OK;
            case DUPLICATE -> MeterMetrics.DUPLICATE;
            case NOT_METERED -> MeterMetrics.SKIPPED;
        });
        if (result.slotReleased()) {
            metrics.slotReleased();
        }
        log.debug("Applied query {} rg={} meter={} usageMs={} day={} -> {}", e.queryId(), e.resourceGroup(), e.meter(), e.usageMs(), day, result);
        return true;
    }

    private void commit(Map<TopicPartition, OffsetAndMetadata> offsets)
    {
        if (offsets.isEmpty()) {
            return;
        }
        try {
            consumer.commitSync(offsets, COMMIT_TIMEOUT);
        }
        catch (WakeupException e) {
            if (running.get()) {
                throw e;
            }
            // The first WakeupException clears KafkaConsumer's wakeup flag, so retry once to commit applied offsets before shutdown.
            try {
                consumer.commitSync(offsets, SHUTDOWN_COMMIT_TIMEOUT);
            }
            catch (CommitFailedException | RebalanceInProgressException | RetriableException | WakeupException retryFailure) {
                log.warn("Offset commit on shutdown failed; these records may be applied again: {}", retryFailure.toString());
            }
        }
        catch (CommitFailedException | RebalanceInProgressException | RetriableException e) {
            // Applying is idempotent: whoever reads these records again re-applies them harmlessly.
            log.warn("Offset commit failed; these records may be applied again: {}", e.toString());
        }
    }

    private void pause(long ms)
    {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        try {
            while (running.get() && System.nanoTime() < end) {
                Thread.sleep(Math.min(200, Math.max(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()))));
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.set(false);
        }
    }
}
