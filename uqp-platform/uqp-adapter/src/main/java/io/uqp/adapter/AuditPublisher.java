package io.uqp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;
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
    private final AtomicLong dropped = new AtomicLong();
    private final Callback countFailedSend = (metadata, e) -> {
        if (e != null) {
            countDrop(e.toString());
        }
    };

    /** Kafka publisher per LLD §4.4; disabled when no bootstrap servers are configured. */
    static AuditPublisher kafka(String bootstrapServers, String topic)
    {
        if (bootstrapServers == null || bootstrapServers.isBlank()) {
            log.warn("UQP_KAFKA_BOOTSTRAP_SERVERS is not set: COMPLETED audit records are not sent");
            return new AuditPublisher(null, topic);
        }
        return new AuditPublisher(new KafkaProducer<>(producerConfig(bootstrapServers)), topic);
    }

    /** LLD §4.4 producer settings; max.block.ms bounds how long a send waits while Kafka cannot take a record. */
    static Properties producerConfig(String bootstrapServers)
    {
        Properties p = new Properties();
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

    /** @param producer the Kafka producer, or null to discard records */
    AuditPublisher(Producer<String, String> producer, String topic)
    {
        this.producer = producer;
        this.topic = topic;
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

    /** Closes the producer, which first sends what it still buffers (up to the timeout). */
    void close(long timeoutMs)
    {
        if (producer == null) {
            return;
        }
        try {
            producer.close(Duration.ofMillis(Math.max(1, timeoutMs)));
        }
        catch (RuntimeException e) {
            log.warn("Closing the audit producer failed", e);
        }
    }

    private void countDrop(String reason)
    {
        if (dropped.incrementAndGet() % 100 == 1) {
            log.warn("Dropped an audit record ({} so far): {}", dropped.get(), reason);
        }
    }
}
