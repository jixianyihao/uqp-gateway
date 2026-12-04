package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends COMPLETED records with the Kafka producer's own asynchronous send, which buffers them (buffer.memory) and sends
 * them from its own thread. A record that Kafka does not take is dropped and counted.
 */
final class AuditPublisher
{
    private static final Logger log = LoggerFactory.getLogger(AuditPublisher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** null when no Kafka is configured */
    private final Producer<String, String> producer;
    private final String topic;
    private final UsageReceiptPublisher receipts;
    private final AtomicLong dropped = new AtomicLong();
    private final Callback countFailedSend = (metadata, e) -> {
        if (e != null) {
            countDrop(e.toString());
        }
    };

    /** Kafka publisher per LLD §4.4; disabled when no bootstrap servers are configured. */
    static AuditPublisher kafka(String bootstrapServers, String topic, String clientConfigFile)
            throws IOException
    {
        String servers = Objects.requireNonNullElse(bootstrapServers, "");
        Properties config = producerConfig(servers, clientConfigFile);
        Map<String, String> env = System.getenv();
        UsageReceiptPublisher receipts = UsageReceiptPublisher.configure(
                Boolean.parseBoolean(env.getOrDefault("UQP_USAGE_RECEIPT_LOG_ENABLED", "false")),
                env.getOrDefault("UQP_USAGE_RECEIPT_URL", ""), env.getOrDefault("UQP_USAGE_RECEIPT_TOKEN_FILE", ""),
                env.getOrDefault("UQP_USAGE_RECEIPT_CA_FILE", ""));
        if (servers.isBlank()) {
            log.warn("UQP_KAFKA_BOOTSTRAP_SERVERS is not set: Kafka audit publishing is disabled");
            return new AuditPublisher(null, topic, receipts);
        }
        try {
            return new AuditPublisher(new KafkaProducer<>(config), topic, receipts);
        }
        catch (RuntimeException e) {
            receipts.close(0);
            throw e;
        }
    }

    /** LLD §4.4 producer settings; max.block.ms bounds how long a send waits while Kafka cannot take a record. */
    static Properties producerConfig(String bootstrapServers, String clientConfigFile)
            throws IOException
    {
        Properties p = clientConfigFile.isBlank() ? new Properties() : Utils.loadProps(clientConfigFile);
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "50");
        p.put(ProducerConfig.BATCH_SIZE_CONFIG, "65536");
        p.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd");
        p.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, "5242880");
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "10000");
        return p;
    }

    AuditPublisher(Producer<String, String> producer, String topic)
    {
        this(producer, topic, UsageReceiptPublisher.disabled());
    }

    AuditPublisher(Producer<String, String> producer, String topic, UsageReceiptPublisher receipts)
    {
        this.producer = producer;
        this.topic = topic;
        this.receipts = receipts;
    }

    /** Completes handedOff when send returns or the record is dropped. Kafka delivery may finish later. */
    void publishAsync(String key, Map<String, Object> record, Executor workers, CompletableFuture<Void> handedOff)
    {
        receipts.capture(record);
        if (producer == null) {
            handedOff.complete(null);
            return;
        }
        try {
            workers.execute(() -> {
                try {
                    publish(key, record);
                }
                finally {
                    handedOff.complete(null);
                }
            });
        }
        catch (RejectedExecutionException e) {
            countDrop(e.toString());
            handedOff.complete(null);
        }
    }

    /**
     * Hands the record to the producer and returns. While Kafka cannot take it (no topic metadata yet, or the buffer is
     * full) the producer holds the caller for up to max.block.ms, then the record is dropped.
     */
    void publish(String key, Map<String, Object> record)
    {
        if (producer == null) {
            return;
        }
        try {
            // a send Kafka refuses (timeout, record too large) is reported to the callback, not thrown
            producer.send(new ProducerRecord<>(topic, key, MAPPER.writeValueAsString(record)), countFailedSend);
        }
        catch (Exception e) {
            // not serializable, or the producer is closed
            countDrop(e.toString());
        }
    }

    long dropped()
    {
        return dropped.get();
    }

    long receiptFailures()
    {
        return receipts.failures();
    }

    /** Closes the producer, which first sends what it still buffers (up to the timeout). */
    void close(long timeoutMs)
    {
        long start = System.nanoTime();
        try {
            if (producer != null) {
                producer.close(Duration.ofMillis(Math.max(1, timeoutMs)));
            }
        }
        catch (RuntimeException e) {
            log.warn("Closing the audit producer failed", e);
        }
        finally {
            receipts.close(timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    private void countDrop(String reason)
    {
        if (dropped.incrementAndGet() % 100 == 1) {
            log.warn("Dropped an audit record ({} so far): {}", dropped.get(), reason);
        }
    }
}
