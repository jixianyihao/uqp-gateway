/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.spi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.weakref.jmx.MBeanExport;
import org.weakref.jmx.MBeanExporter;
import org.weakref.jmx.Managed;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.requireNonNull;

/**
 * Sends audit records with the Kafka producer's own asynchronous send, which buffers them (buffer.memory) and sends them
 * from its own thread (LLD 4.4). A record that Kafka does not take is dropped and counted.
 */
public class KafkaAuditPublisher
        implements AuditPublisher
{
    private static final Logger log = Logger.get(KafkaAuditPublisher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    private final UqpConfig config;
    private final AtomicLong droppedCount = new AtomicLong();
    private final Callback countFailedSend = (_, e) -> {
        if (e != null) {
            droppedCount.incrementAndGet();
        }
    };
    private volatile Producer<String, byte[]> producer;
    private volatile MBeanExport mbeanExport;

    public KafkaAuditPublisher(UqpConfig config)
    {
        this.config = requireNonNull(config, "config is null");
    }

    @PostConstruct
    public void start()
    {
        if (config.kafkaBootstrapServers().isBlank()) {
            log.info("Kafka bootstrap servers not configured; audit events will be dropped");
            return;
        }
        Properties props = new Properties();
        if (!config.kafkaClientConfigFile().isBlank()) {
            Path p = Path.of(config.kafkaClientConfigFile());
            if (Files.isRegularFile(p)) {
                try (InputStream is = Files.newInputStream(p)) {
                    props.load(is);
                }
                catch (Exception e) {
                    log.warn(e, "Failed reading kafka client config %s", p);
                }
            }
        }
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, config.kafkaBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        props.put(ProducerConfig.LINGER_MS_CONFIG, "50");
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, "65536");
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd");
        props.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, "5242880");
        useProducer(new KafkaProducer<>(props));
        try {
            // LLD 9.1: uqp_audit_dropped_total, scraped through JMX
            mbeanExport = MBeanExporter.withPlatformMBeanServer().exportWithGeneratedName(this);
        }
        catch (RuntimeException e) {
            log.warn(e, "Could not export UQP audit metrics");
        }
    }

    void useProducer(Producer<String, byte[]> producer)
    {
        this.producer = requireNonNull(producer, "producer is null");
    }

    /**
     * Closes the producer, which first sends what it still buffers (for up to a few seconds).
     */
    @PreDestroy
    public void stop()
    {
        Producer<String, byte[]> p = producer;
        if (p != null) {
            try {
                p.close(CLOSE_TIMEOUT);
            }
            catch (RuntimeException e) {
                log.warn(e, "Error closing KafkaAuditPublisher");
            }
        }
        MBeanExport export = mbeanExport;
        if (export != null) {
            export.unexport();
        }
    }

    @Override
    public void publish(String topic, String key, Map<String, Object> payload)
    {
        Producer<String, byte[]> p = producer;
        if (p == null) {
            return;
        }
        try {
            // A send Kafka refuses (timeout, record too large) is reported to the callback, not thrown
            var _ = p.send(new ProducerRecord<>(topic, key, MAPPER.writeValueAsBytes(payload)), countFailedSend);
        }
        catch (Exception _) {
            // Not serializable, or the producer is closed
            droppedCount.incrementAndGet();
        }
    }

    /**
     * Records dropped: not serializable, or Kafka did not take them (LLD 9.1 uqp_audit_dropped_total).
     */
    @Managed
    public long getDroppedCount()
    {
        return droppedCount.get();
    }
}
