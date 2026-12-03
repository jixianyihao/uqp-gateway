package io.uqp.meter;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/** Completion records shaped like the real producers' output. */
final class Fixtures
{
    // The gateway's tag line (LLD §2.5); the meter ignores uqp.tenant and frees the tenant's set from the slot record.
    static final String ANALYTIC_TAGS = "[\"uqp.tenant=public\",\"uqp.rg=rg_default\",\"uqp.wl=ADHOC\",\"uqp.ds=10\"]";
    static final String WEBSITE_TAGS = "[\"uqp.wl=SERVING\",\"uqp.ds=10\"]";

    private Fixtures() {}

    /** A real QueryCompletedEvent from Trino 484's Kafka listener, with the plan fields cut. */
    static String trinoFixture()
    {
        try (InputStream in = Fixtures.class.getResourceAsStream("/trino-query-completed.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Trino listener record; {@code cpuTime} is raw JSON (a number, or a quoted string). */
    static String trino(String queryId, String cpuTime, String clientTags, String state, String endTime)
    {
        return """
                {"eventPayload":{"metadata":{"queryId":"%s","query":"SELECT 1","queryState":"%s"},\
                "statistics":{"cpuTime":%s,"failedCpuTime":0.0,"wallTime":4.696429632},\
                "context":{"user":"alice","clientTags":%s,"source":"bd-cli"},\
                "createTime":"2026-12-01T23:48:34.025476071Z","endTime":"%s"},"eventMetadata":{}}"""
                .formatted(queryId, state, cpuTime, clientTags, endTime);
    }

    static String trino(String queryId, String cpuTime, String endTime)
    {
        return trino(queryId, cpuTime, ANALYTIC_TAGS, "FINISHED", endTime);
    }

    /** uqp-adapter record in the shape it is published today. */
    static String adapter(String queryId, String engine, String state, long sparkExecTimeMs, long wallTimeMs, String timestamp)
    {
        return """
                {"eventType":"COMPLETED","queryId":"%s","user":"alice","resourceGroup":"rg_default","dataSource":"48",\
                "workload":"ADHOC","engine":"%s","usage":"analytic","state":"%s","cpuTimeMs":3,"sparkExecTimeMs":%d,\
                "wallTimeMs":%d,"rows":1,"bytes":22,"timestamp":"%s"}"""
                .formatted(queryId, engine, state, sparkExecTimeMs, wallTimeMs, timestamp);
    }

    /** A clock tests can move. */
    static final class MutableClock
            extends Clock
    {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start)
        {
            now = new AtomicReference<>(start);
        }

        void advance(Duration d)
        {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return this;
        }

        @Override
        public Instant instant()
        {
            return now.get();
        }
    }
}
