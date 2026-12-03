package io.uqp.adapter;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditPublisherTest
{
    @Test
    void handsEachRecordToTheProducer()
    {
        // no queue or sender thread of our own: the record is with Kafka's producer when publish returns
        MockProducer<String, String> kafka = new MockProducer<>(true, new StringSerializer(), new StringSerializer());
        AuditPublisher publisher = new AuditPublisher(kafka, "uqp-audit-adapter");
        publisher.publish("q1", Map.of("queryId", "q1", "rows", 3));
        publisher.publish("q2", Map.of("queryId", "q2"));

        assertEquals(List.of("q1", "q2"), kafka.history().stream().map(ProducerRecord::key).toList());
        assertTrue(kafka.history().stream().allMatch(r -> "uqp-audit-adapter".equals(r.topic())));
        assertEquals(Map.of("queryId", "q1", "rows", 3), TestAdapter.json(kafka.history().getFirst().value()));
        assertEquals(0, publisher.dropped());
        publisher.close(1_000);
        assertTrue(kafka.closed());
    }

    @Test
    void countsWhatKafkaDoesNotTake()
    {
        MockProducer<String, String> kafka = new MockProducer<>(false, new StringSerializer(), new StringSerializer());
        AuditPublisher publisher = new AuditPublisher(kafka, "uqp-audit-adapter");

        // refused later (delivery timeout, broker error): reported to the send callback
        publisher.publish("q1", Map.of("i", 1));
        publisher.publish("q2", Map.of("i", 2));
        assertTrue(kafka.errorNext(new TimeoutException("Kafka is unreachable")));
        assertTrue(kafka.completeNext());
        assertEquals(1, publisher.dropped());

        // not serializable
        publisher.publish("q3", Map.of("bad", new Object()));
        assertEquals(2, publisher.dropped());

        // the closed producer refuses later sends
        publisher.close(1_000);
        publisher.publish("q4", Map.of("i", 4));
        assertEquals(3, publisher.dropped());
        assertEquals(2, kafka.history().size());
    }

    @Test
    void unreachableKafkaHoldsASendForAtMostMaxBlockMs()
            throws Exception
    {
        // R21, the accepted cost of having no queue of our own: the send waits up to max.block.ms, then the record is dropped
        AuditPublisher publisher = new AuditPublisher(TestAdapter.unreachableKafka(500), "uqp-audit-adapter");
        long start = System.nanoTime();
        publisher.publish("q1", Map.of("i", 1));
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(tookMs < 5_000, "the send took " + tookMs + " ms");
        assertEquals(1, publisher.dropped());
        publisher.close(1_000);
    }

    @Test
    void withoutKafkaRecordsAreDiscarded()
    {
        AuditPublisher publisher = AuditPublisher.kafka("", "uqp-audit-adapter");
        publisher.publish("q1", Map.of("i", 1));
        assertEquals(0, publisher.dropped());
        publisher.close(1_000);
    }
}
