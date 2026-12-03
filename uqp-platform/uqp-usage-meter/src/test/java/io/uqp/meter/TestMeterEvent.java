package io.uqp.meter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static io.uqp.meter.Fixtures.ANALYTIC_TAGS;
import static io.uqp.meter.Fixtures.WEBSITE_TAGS;
import static io.uqp.meter.Fixtures.adapter;
import static io.uqp.meter.Fixtures.trino;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestMeterEvent
{
    private static final Instant KAFKA_TIME = Instant.parse("2026-12-01T23:50:00Z");
    private static final String END = "2026-12-01T23:48:38.721905704Z";

    private static MeterEvent parse(String json)
            throws MeterEvent.FormatException
    {
        return MeterEvent.parse(json, KAFKA_TIME);
    }

    @Test
    void realTrinoListenerRecord()
            throws Exception
    {
        MeterEvent e = parse(Fixtures.trinoFixture());
        assertEquals("20261201_234833_00000_c2mui", e.queryId());
        assertEquals(MeterEvent.CPU, e.meter());
        assertEquals("rg_default", e.resourceGroup());
        assertEquals("alice", e.account());
        assertEquals(1732, e.usageMs());
        assertEquals(Instant.parse(END), e.endTime());
        assertEquals("", e.sparkPool());
        assertTrue(e.analytic());
    }

    // F04: the listener always writes decimal seconds; 10,000 s and more must not be read as millis.
    @ParameterizedTest
    @CsvSource({
            "0.193000000, 193",
            "1.732000000, 1732",
            "9999.000000000, 9999000",
            "10000.000000000, 10000000",
            "12345.678000000, 12345678",
            "24000.000000000, 24000000",
            "1e6, 1000000000",
            "2, 2000",
            "0.0, 0",
            "0.000400000, 0",
            "0.000500000, 1",
    })
    void cpuTimeIsDecimalSecondsAtAnySize(String raw, long expectedMs)
            throws Exception
    {
        assertEquals(expectedMs, parse(trino("q1", raw, END)).usageMs());
    }

    // Units follow Trino's own parser (Airlift units, as Trino writes them: 1.50s); a bare number is seconds; ISO-8601 in either case.
    @ParameterizedTest
    @CsvSource({
            "PT1.5S, 1500",
            "pt1.5s, 1500",
            "PT2H, 7200000",
            "2.5s, 2500",
            "1.50s, 1500",
            "350ms, 350",
            "350.00ms, 350",
            "350 ms, 350",
            "2m, 120000",
            "1.5h, 5400000",
            "1d, 86400000",
            "10us, 0",
            "1500000ns, 2",
            "12.5, 12500",
    })
    void cpuTimeStringsNeedAnExplicitUnitOrIsoForm(String text, long expectedMs)
            throws Exception
    {
        assertEquals(expectedMs, parse(trino("q1", "\"" + text + "\"", END)).usageMs());
    }

    // "350MS": Trino's units are lower case; "99999999999999999999d" does not fit in a long of milliseconds.
    @ParameterizedTest
    @ValueSource(strings = {"null", "true", "\"\"", "\"abc\"", "\"-1.0\"", "-1", "\"PT-1S\"", "1e999999999", "1e2147483647", "\"1e2147483647s\"",
            "\"5 parsecs\"", "\"350MS\"", "\"99999999999999999999d\"", "{}"})
    void invalidCpuTimeIsAFormatError(String raw)
    {
        assertThrows(MeterEvent.FormatException.class, () -> parse(trino("q1", raw, END)));
    }

    @Test
    void missingCpuTimeIsAFormatError()
    {
        String json = trino("q1", "1.0", END).replace("\"cpuTime\":1.0,", "");
        assertThrows(MeterEvent.FormatException.class, () -> parse(json));
    }

    @Test
    void failedTrinoQueriesAreCharged()
            throws Exception
    {
        MeterEvent e = parse(trino("q1", "3.500000000", ANALYTIC_TAGS, "FAILED", END));
        assertTrue(e.analytic());
        assertEquals(3500, e.usageMs());
    }

    // F07: the website entry has no group of its own and must not be charged to an analytic one.
    @ParameterizedTest
    @ValueSource(strings = {
            WEBSITE_TAGS,
            "[]",
            "[\"uqp.rg=rg_default\",\"uqp.wl=SERVING\",\"uqp.ds=10\"]",
            "[\"uqp.rg=\",\"uqp.wl=ADHOC\"]",
            "[\"uqp.rgx=rg_default\"]",
    })
    void websiteAndUntaggedTrinoQueriesAreNotCharged(String tags)
            throws Exception
    {
        MeterEvent e = parse(trino("q1", "\"not needed\"", tags, "FINISHED", END));
        assertFalse(e.analytic());
        assertEquals("q1", e.queryId());
    }

    // The gateway appends its uqp.* tags after the client's own tags, so the last value is the gateway's.
    @Test
    void theGatewaysTagsComeLastAndWin()
            throws Exception
    {
        String tags = "[\"uqp.rg=rg_vip\",\"uqp.wl=SERVING\",\"team=bi\",\"uqp.rg=rg_default\",\"uqp.wl=ADHOC\",\"uqp.ds=10\"]";
        MeterEvent e = parse(trino("q1", "1.0", tags, "FINISHED", END));
        assertTrue(e.analytic());
        assertEquals("rg_default", e.resourceGroup());
    }

    @Test
    void trinoRecordWithoutClientTagsIsNotCharged()
            throws Exception
    {
        String json = trino("q1", "1.0", END).replace("\"clientTags\":" + ANALYTIC_TAGS + ",", "");
        assertFalse(parse(json).analytic());
    }

    @Test
    void realDbAdapterRecordOnlyReleases()
            throws Exception
    {
        String json = """
                {"eventType":"COMPLETED","queryId":"20261201_234842_00007_dbag1x0","user":"alice","resourceGroup":"rg_default",\
                "dataSource":"48","workload":"ADHOC","engine":"MYSQL","usage":"analytic","state":"FINISHED","cpuTimeMs":3,\
                "sparkExecTimeMs":0,"wallTimeMs":4,"rows":1,"bytes":22,"timestamp":"2026-12-01T23:48:42.655736543Z"}""";
        MeterEvent e = parse(json);
        assertTrue(e.analytic());
        assertEquals(MeterEvent.NONE, e.meter());
        assertEquals(0, e.usageMs());
        assertEquals("alice", e.account());
        assertEquals(Instant.parse("2026-12-01T23:48:42.655736543Z"), e.endTime());
    }

    @Test
    void finishedSparkUsesExecutionTime()
            throws Exception
    {
        MeterEvent e = parse(adapter("q1", "SPARK", "FINISHED", 5_000, 6_000, END));
        assertEquals(MeterEvent.SPARK, e.meter());
        assertEquals(5_000, e.usageMs());
    }

    // F08: a present 0 must fall back to the occupancy (wall) time.
    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "CANCELED"})
    void failedOrCancelledSparkIsChargedItsOccupancy(String state)
            throws Exception
    {
        assertEquals(7_200_000, parse(adapter("q1", "SPARK", state, 0, 7_200_000, END)).usageMs());
    }

    @Test
    void lldAdapterFieldsWin()
            throws Exception
    {
        String json = """
                {"recordType":"COMPLETED","queryId":"q9","account":"bob","user":"alice","resourceGroup":"rg_etl",\
                "sparkPool":"pool-b","workload":"ETL","engine":"SPARK","state":"FAILED","usageMs":9000,"elapsedMs":9000,\
                "sparkExecTimeMs":5000,"endTime":1764632918721}""";
        MeterEvent e = parse(json);
        assertEquals("bob", e.account());
        assertEquals("rg_etl", e.resourceGroup());
        assertEquals("pool-b", e.sparkPool());
        assertEquals(9_000, e.usageMs());
        assertEquals(Instant.ofEpochMilli(1764632918721L), e.endTime());
    }

    // The COMPLETED record exactly as uqp-adapter builds it now (AdapterServer.completedRecord, Jackson keeps nulls).
    private static String currentAdapterRecord(String engine, String workload, String sparkPool, String usageMs, String state, Instant end)
    {
        long create = end.minusSeconds(7_200).toEpochMilli();
        return """
                {"recordType":"COMPLETED","recordId":"0b6f6e64-5f1e-4c55-9d43-6d3f3c1f2a10","recordTime":%d,\
                "queryId":"20261202_010000_00012_x7k2m","adapterGroup":"spark-pool-a","adapterInstance":"uqp-spark-adapter-0",\
                "account":"alice","user":"alice","resourceGroup":"rg_default","sparkPool":%s,"workload":"%s","cid":"30",\
                "engine":"%s","catalog":"spark_default","schema":"default","sql":"SELECT 1","state":"%s",\
                "errorName":null,"errorMessage":null,"createTime":%d,"endTime":%d,"elapsedMs":7200000,"queuedMs":3,\
                "usageMs":%s,"rows":0,"bytes":0,"sparkExecTimeMs":0,"wallTimeMs":7200000}"""
                .formatted(end.toEpochMilli() + 5, sparkPool, workload, engine, state, create, end.toEpochMilli(), usageMs);
    }

    @Test
    void currentAdapterRecords()
            throws Exception
    {
        Instant end = Instant.parse("2026-12-02T01:00:00Z");

        // A cancelled Spark query (FAILED, no execution time) is charged its two hours in the pool.
        MeterEvent spark = parse(currentAdapterRecord("SPARK", "ADHOC", "\"pool-a\"", "7200000", "FAILED", end));
        assertTrue(spark.analytic());
        assertEquals(MeterEvent.SPARK, spark.meter());
        assertEquals("alice", spark.account());
        assertEquals("rg_default", spark.resourceGroup());
        assertEquals("pool-a", spark.sparkPool());
        assertEquals(7_200_000, spark.usageMs());
        assertEquals(end, spark.endTime());

        // db-adapter: no usage (usageMs null), no pool; the record still releases the slot.
        MeterEvent db = parse(currentAdapterRecord("MYSQL", "ETL", "null", "null", "FINISHED", end));
        assertTrue(db.analytic());
        assertEquals(MeterEvent.NONE, db.meter());
        assertEquals(0, db.usageMs());
        assertEquals("", db.sparkPool());

        // Website entry: the adapter still fills in rg_default, but workload SERVING is never charged.
        assertFalse(parse(currentAdapterRecord("MYSQL", "SERVING", "null", "null", "FINISHED", end)).analytic());
        assertFalse(parse(currentAdapterRecord("SPARK", "SERVING", "null", "7200000", "FINISHED", end)).analytic());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"usage\":\"analytic\"|\"usage\":\"serving\"",
            "\"workload\":\"ADHOC\"|\"workload\":\"SERVING\"",
            "\"resourceGroup\":\"rg_default\"|\"resourceGroup\":\"\"",
            "\"resourceGroup\":\"rg_default\",|",
            "\"eventType\":\"COMPLETED\"|\"eventType\":\"SUBMITTED\"",
    })
    void websiteAndNonCompletionAdapterRecordsAreNotCharged(String edit)
            throws Exception
    {
        String[] parts = edit.split("\\|", -1);
        String json = adapter("q1", "SPARK", "FINISHED", 5_000, 6_000, END).replace(parts[0], parts[1]);
        assertFalse(parse(json).analytic());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "not json",
            "[]",
            "42",
            "{\"eventPayload\":{\"metadata\":{},\"statistics\":{}}}",
            "{\"eventType\":\"COMPLETED\",\"resourceGroup\":\"rg_default\",\"user\":\"alice\",\"engine\":\"SPARK\"}",
            "{\"eventType\":\"COMPLETED\",\"queryId\":\"q1\",\"resourceGroup\":\"rg_default\",\"engine\":\"SPARK\"}",
    })
    void malformedRecordsAreFormatErrors(String json)
    {
        assertThrows(MeterEvent.FormatException.class, () -> parse(json));
    }

    @Test
    void nullRecordIsAFormatError()
    {
        assertThrows(MeterEvent.FormatException.class, () -> parse(null));
    }

    @Test
    void endTimeFormats()
            throws Exception
    {
        Instant t = Instant.parse("2026-12-01T23:48:38.721Z");
        for (String raw : new String[] {
                "\"2026-12-01T23:48:38.721Z\"",
                "\"2026-12-02T07:48:38.721+08:00\"",
                Long.toString(t.toEpochMilli()),
                "\"" + t.toEpochMilli() + "\"",
                t.getEpochSecond() + ".721000000",
        }) {
            String json = "{\"eventType\":\"COMPLETED\",\"queryId\":\"q1\",\"user\":\"alice\",\"resourceGroup\":\"rg\",\"endTime\":" + raw + "}";
            assertEquals(t, parse(json).endTime(), raw);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"yesterday\"", "0", "-5", "\"\"", "1e999999999", "1e2147483647", "1e-2147483647"})
    void unusableEndTimeFallsBackToTheKafkaRecordTime(String raw)
            throws Exception
    {
        String json = "{\"eventType\":\"COMPLETED\",\"queryId\":\"q1\",\"user\":\"alice\",\"resourceGroup\":\"rg\",\"endTime\":" + raw + "}";
        assertEquals(KAFKA_TIME, parse(json).endTime());
    }
}
