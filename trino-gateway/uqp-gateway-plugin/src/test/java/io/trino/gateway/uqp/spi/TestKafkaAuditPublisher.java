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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.gateway.uqp.config.UqpConfig;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class TestKafkaAuditPublisher
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void handsEachRecordToTheProducer()
            throws Exception
    {
        // No queue or sender thread of our own: Kafka's producer buffers and sends, and the SQL goes out whole
        MockProducer<String, byte[]> kafka = new MockProducer<>(true, new StringSerializer(), new ByteArraySerializer());
        KafkaAuditPublisher publisher = publisherWith(kafka);
        String bigSql = "SELECT '" + "x".repeat(30_000) + "'";

        publisher.publish("uqp-audit", "q1", Map.of("recordType", "SUBMITTED", "sql", bigSql, "sqlHash", "h1"));
        publisher.publish("uqp-audit", null, Map.of("recordType", "REJECTED"));

        assertThat(kafka.history()).extracting(ProducerRecord::topic, ProducerRecord::key)
                .containsExactly(tuple("uqp-audit", "q1"), tuple("uqp-audit", null));
        Map<String, Object> first = MAPPER.readValue(kafka.history().getFirst().value(), new TypeReference<>() {});
        assertThat(first).containsEntry("sql", bigSql).containsEntry("sqlHash", "h1").doesNotContainKey("sqlTruncated");
        assertThat(publisher.getDroppedCount()).isZero();
    }

    @Test
    void countsWhatKafkaDoesNotTake()
    {
        MockProducer<String, byte[]> kafka = new MockProducer<>(false, new StringSerializer(), new ByteArraySerializer());
        KafkaAuditPublisher publisher = publisherWith(kafka);

        // Refused later (buffer full for max.block.ms, delivery timeout): reported to the send callback
        publisher.publish("t", null, Map.of("recordType", "SUBMITTED"));
        publisher.publish("t", null, Map.of("recordType", "SUBMITTED"));
        assertThat(kafka.errorNext(new TimeoutException("Kafka is unreachable"))).isTrue();
        assertThat(kafka.completeNext()).isTrue();
        assertThat(publisher.getDroppedCount()).isEqualTo(1);

        // Not serializable
        publisher.publish("t", null, Map.of("recordType", "SUBMITTED", "bad", new Object()));
        assertThat(publisher.getDroppedCount()).isEqualTo(2);

        // stop() closes the producer, which refuses later sends
        publisher.stop();
        assertThat(kafka.closed()).isTrue();
        publisher.publish("t", null, Map.of("recordType", "SUBMITTED"));
        assertThat(publisher.getDroppedCount()).isEqualTo(3);
        assertThat(kafka.history()).hasSize(2);
    }

    @Test
    void explicitlyConfiguredFileMustBeReadable(@TempDir Path directory)
    {
        KafkaAuditPublisher publisher = new KafkaAuditPublisher(UqpConfig.fromProperties(Map.of(
                "uqp.kafka.client-config-file", directory.resolve("missing").toString())));
        assertThatThrownBy(publisher::start)
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("uqp.kafka.client-config-file");
    }

    @Test
    void withoutKafkaRecordsAreDiscarded()
    {
        KafkaAuditPublisher publisher = new KafkaAuditPublisher(UqpConfig.fromProperties(Map.of()));
        publisher.start();

        publisher.publish("t", null, Map.of("recordType", "SUBMITTED"));

        assertThat(publisher.getDroppedCount()).isZero();
        publisher.stop();
    }

    @Test
    void asyncQueueSaturationDropsWithoutBlockingCaller()
            throws Exception
    {
        CountDownLatch blockSender = new CountDownLatch(1);
        CountDownLatch firstStarted = new CountDownLatch(1);
        MockProducer<String, byte[]> kafka = new MockProducer<>(true, new StringSerializer(), new ByteArraySerializer());
        KafkaAuditPublisher publisher = publisherWith(kafka);
        ExecutorService exec = KafkaAuditPublisher.newAsyncExecutor(1);
        publisher.useExecutor(exec);
        // Occupy single worker thread so queue (capacity 1) saturates immediately
        exec.execute(() -> {
            firstStarted.countDown();
            try {
                blockSender.await(5, TimeUnit.SECONDS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();

        publisher.publish("t", "k1", Map.of("recordType", "SUBMITTED"));
        publisher.publish("t", "k2", Map.of("recordType", "SUBMITTED"));
        assertThat(publisher.getDroppedCount()).isEqualTo(1);

        blockSender.countDown();
        publisher.stop();
        assertThat(kafka.history()).hasSize(1);
    }

    private static KafkaAuditPublisher publisherWith(MockProducer<String, byte[]> kafka)
    {
        KafkaAuditPublisher publisher = new KafkaAuditPublisher(UqpConfig.fromProperties(Map.of()));
        publisher.useProducer(kafka);
        return publisher;
    }
}
