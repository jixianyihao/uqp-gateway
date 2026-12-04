package io.uqp.spark;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.spark.SparkConf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class StageCpuPublisher implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(StageCpuPublisher.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "spark.uqp.stageCpu.";
    private final String source;
    private final String pool;
    private final String topic;
    private final Properties props = new Properties();
    private final AtomicLong dropped = new AtomicLong();
    private final ThreadPoolExecutor worker;
    private KafkaProducer<String, String> producer; // accessed only by the publisher thread or after it exits

    StageCpuPublisher(SparkConf conf) {
        source = required(conf, "sourceId");
        pool = required(conf, "sparkPool");
        topic = conf.get(PREFIX + "topic", "uqp-spark-stage-cpu");
        String propertiesFile = conf.get(PREFIX + "kafkaProperties", "");
        if (!propertiesFile.isBlank()) {
            try (var in = Files.newInputStream(Path.of(propertiesFile))) {
                props.load(in);
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot read stage CPU Kafka client properties", e);
            }
        }
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, required(conf, "bootstrapServers"));
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        props.putIfAbsent(ProducerConfig.MAX_BLOCK_MS_CONFIG, "1000");
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1024), r -> {
            Thread t = new Thread(r, "uqp-stage-cpu-kafka");
            t.setDaemon(true);
            return t;
        }) {
            @Override protected void terminated() {
                if (producer != null) producer.close(Duration.ofSeconds(2));
            }
        };
    }

    private static String required(SparkConf conf, String key) {
        String value = conf.get(PREFIX + key, "").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Missing " + PREFIX + key);
        return value;
    }

    void offer(StageCpuTracker.Sample sample) {
        try {
            worker.execute(() -> send(sample));
        } catch (RejectedExecutionException e) {
            drop(1, "publisher queue full or closed");
        }
    }

    private void send(StageCpuTracker.Sample sample) {
        try {
            if (producer == null) producer = new KafkaProducer<>(props);
            String value = JSON.writeValueAsString(Map.of(
                    "schemaVersion", 1, "recordType", "SPARK_STAGE_CPU",
                    "sourceId", source, "sparkPool", pool, "account", sample.account(),
                    "queryId", sample.queryId(), "sparkExecutorCpuMs", sample.cpuMs()));
            producer.send(new ProducerRecord<>(topic, sample.queryId(), value), (metadata, error) -> {
                if (error != null) drop(1, error.getClass().getSimpleName());
            });
        } catch (Exception e) {
            drop(1, e.getClass().getSimpleName());
        }
    }

    private void drop(long count, String reason) {
        long total = dropped.addAndGet(count);
        if (count > 0 && (count > 1 || (total & (total - 1)) == 0)) {
            LOG.warn("Dropped UQP stage CPU summaries: total={}, reason={}", total, reason);
        }
    }

    long dropped() {
        return dropped.get();
    }

    @Override public void close() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(3, TimeUnit.SECONDS)) {
                drop(worker.shutdownNow().size(), "driver shutdown");
            }
        } catch (InterruptedException e) {
            drop(worker.shutdownNow().size(), "interrupted driver shutdown");
            Thread.currentThread().interrupt();
        }
    }
}
