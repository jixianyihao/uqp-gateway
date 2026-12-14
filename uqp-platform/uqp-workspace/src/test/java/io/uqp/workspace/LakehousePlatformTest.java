package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.analytics.AnalyticsService;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.PrepSqlCompiler;
import io.uqp.workspace.support.PrepSqlCompiler.Purpose;
import io.uqp.workspace.support.SqlSafetyGuard;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LakehousePlatformTest
{
    @Test
    void prepSqlCompilerGeneratesSafeCteChain()
            throws Exception
    {
        JsonNode steps = WorkspaceJson.MAPPER.readTree("""
                [
                  {"type": "SELECT_COLS", "columns": ["orderkey", "orderpriority", "totalprice"]},
                  {"type": "FILTER", "column": "totalprice", "operator": ">", "value": "1000"},
                  {"type": "DERIVE", "alias": "price_k", "expression": "ROUND(totalprice / 1000.0, 2)"},
                  {"type": "AGGREGATE", "groupBy": ["orderpriority"], "metrics": [{"func": "COUNT", "column": "*", "alias": "cnt"}, {"func": "SUM", "column": "price_k", "alias": "sum_k"}]},
                  {"type": "SORT", "column": "sum_k", "direction": "DESC"},
                  {"type": "LIMIT", "limit": 10}
                ]
                """);
        String sql = PrepSqlCompiler.compile("TRINO", "tpch", "tiny", "orders", steps);
        assertTrue(sql.contains("FROM tpch.tiny.orders"));
        assertTrue(sql.contains("WHERE totalprice > 1000"));
        assertTrue(sql.contains("AS price_k"));
        assertTrue(sql.contains("GROUP BY orderpriority"));
        assertTrue(sql.contains("ORDER BY sum_k DESC"));
        assertTrue(sql.contains("LIMIT 10"));
        assertTrue(SqlSafetyGuard.isReadOnlySql(sql));
    }

    @Test
    void prepJobRetainsUserLimitsWhilePreviewCapsTheFinalResult() throws Exception
    {
        var flow = WorkspaceJson.MAPPER.readTree("""
                {"sourceEngine":"TRINO","sourceCatalog":"datalake","sourceSchema":"device","sourceTable":"activation",
                 "steps":[{"type":"SORT","column":"devices","direction":"DESC"},{"type":"LIMIT","limit":1000},
                          {"type":"FILTER","column":"devices","operator":">","value":"5"}]}
                """);
        String job = PrepSqlCompiler.compile(flow, Purpose.JOB);
        String preview = PrepSqlCompiler.compile(flow, Purpose.PREVIEW);
        assertEquals(job + "\nLIMIT 200", preview);
        assertTrue(job.contains("ORDER BY devices DESC\n  LIMIT 1000"), job);
        assertTrue(job.indexOf("LIMIT 1000") < job.indexOf("WHERE devices > 5"));
        assertTrue(job.endsWith("ORDER BY devices DESC"));
        assertTrue(SqlSafetyGuard.isReadOnlySql(job));
        for (int explicit : new int[] {10, 200, 1000, 25000}) {
            var steps = WorkspaceJson.MAPPER.createArrayNode();
            steps.addObject().put("type", "LIMIT").put("limit", explicit);
            var sql = PrepSqlCompiler.compile("TRINO", "datalake", "device", "activation", steps, Purpose.JOB);
            assertTrue(sql.contains("LIMIT " + explicit + "\n"), sql);
            assertEquals(sql + "\nLIMIT 200", PrepSqlCompiler.compile("TRINO", "datalake", "device", "activation", steps));
        }
        assertEquals("SELECT *\nFROM datalake.device.activation",
                PrepSqlCompiler.compile("SPARK", "datalake", "device", "activation", null, Purpose.JOB));
        assertEquals("SELECT *\nFROM datalake.device.activation\nLIMIT 200",
                PrepSqlCompiler.compile("TRINO", "datalake", "device", "activation", null));
    }

    @Test
    void prepJobRejectsInvalidStepsAndDerivedQueries() throws Exception
    {
        for (String step : new String[] {
                "{\"type\":\"DERIVE\",\"alias\":\"x\",\"expression\":\"(SELECT 1)\"}",
                "{\"type\":\"DERIVE\",\"alias\":\"x\",\"expression\":\"1) AS other, (2\"}",
                "{\"type\":\"DERIVE\",\"alias\":\"x\",\"expression\":\"?\"}",
                "{\"type\":\"SELECT_COLS\",\"columns\":[]}",
                "{\"type\":\"LIMIT\",\"limit\":-1}", "{\"type\":\"LIMIT\",\"limit\":1.5}",
                "{\"type\":\"SORT\",\"column\":\"id\",\"direction\":\"invalid\"}"}) {
            JsonNode steps = WorkspaceJson.MAPPER.readTree("[" + step + "]");
            assertThrows(WorkspaceApiException.class, () ->
                    PrepSqlCompiler.compile("TRINO", "datalake", "device", "activation", steps, Purpose.JOB), step);
        }
        var filter = WorkspaceJson.MAPPER.readTree("""
                [{"type":"FILTER","column":"channel","operator":"CONTAINS","value":"AA_10%'"}]
                """);
        assertTrue(PrepSqlCompiler.compile("TRINO", "datalake", "device", "activation", filter, Purpose.JOB)
                .contains("LIKE '%AA!_10!%''%' ESCAPE '!'"));
    }

    @Test
    void prepSqlCompilerRejectsSqlInjectionIdentifiersAndDml()
            throws Exception
    {
        JsonNode badFilter = WorkspaceJson.MAPPER.readTree("""
                [{"type": "FILTER", "column": "id; DROP TABLE users--", "operator": "=", "value": "1"}]
                """);
        assertThrows(WorkspaceApiException.class, () ->
                PrepSqlCompiler.compile("TRINO", "tpch", "tiny", "orders", badFilter));

        JsonNode badDerive = WorkspaceJson.MAPPER.readTree("""
                [{"type": "DERIVE", "alias": "x", "expression": "1; DELETE FROM orders"}]
                """);
        assertThrows(WorkspaceApiException.class, () ->
                PrepSqlCompiler.compile("TRINO", "tpch", "tiny", "orders", badDerive));
    }

    @Test
    void sqlSafetyGuardAllowsSelectAndRejectsMutations()
    {
        assertTrue(SqlSafetyGuard.isReadOnlySql("-- comment\nSELECT * FROM tpch.tiny.nation LIMIT 5;"));
        assertTrue(SqlSafetyGuard.isReadOnlySql("WITH a AS (SELECT 1) SELECT * FROM a"));
        assertTrue(SqlSafetyGuard.isReadOnlySql("DESCRIBE tpch.tiny.orders"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("DROP TABLE orders"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("SELECT 1; DELETE FROM orders"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("INSERT INTO t VALUES (1)"));
    }

    @Test
    void alertThresholdEvaluatorCoversAllOperators()
    {
        assertTrue(AnalyticsService.evaluateThreshold("GT", 10.5, 10.0));
        assertFalse(AnalyticsService.evaluateThreshold("GT", 10.0, 10.0));
        assertTrue(AnalyticsService.evaluateThreshold("GTE", 10.0, 10.0));
        assertTrue(AnalyticsService.evaluateThreshold("LT", 4.9, 5.0));
        assertTrue(AnalyticsService.evaluateThreshold("LTE", 5.0, 5.0));
        assertTrue(AnalyticsService.evaluateThreshold("EQ", 42.0, 42.0));
        assertTrue(AnalyticsService.evaluateThreshold("NEQ", 41.0, 42.0));
        assertTrue(AnalyticsService.evaluateThreshold("ROW_COUNT_GT", 3, 2));
    }

    @Test
    void outboundUrlGuardBlocksMetadataAndNonHttpSchemes()
    {
        URI valid = OutboundUrlGuard.validate("https://api.openai.com/v1/chat/completions", java.util.Set.of("api.openai.com"));
        assertEquals("api.openai.com", valid.getHost());

        assertThrows(WorkspaceApiException.class, () ->
                OutboundUrlGuard.validate("http://169.254.169.254/latest/meta-data/"));
        assertThrows(WorkspaceApiException.class, () ->
                OutboundUrlGuard.validate("http://metadata.google.internal/computeMetadata/v1/"));
        assertThrows(WorkspaceApiException.class, () ->
                OutboundUrlGuard.validate("file:///etc/passwd"));
        assertThrows(WorkspaceApiException.class, () ->
                OutboundUrlGuard.validate("gopher://127.0.0.1:6379/_INFO"));
    }

    @Test
    void aesSecretEncryptionRoundtripsAndNeverExposesPlaintext()
    {
        byte[] key = "uqp-test-session-secret-key-32bytes!".getBytes(StandardCharsets.UTF_8);
        WorkspaceAuth auth = new WorkspaceAuth(key, key, null, null, "http://127.0.0.1/sso", "uqp", null, Clock.systemUTC());
        String raw = "sk-live-enterprise-secret-9876543210";
        String enc = auth.encryptSecret(raw);
        assertNotEquals(raw, enc);
        assertFalse(enc.contains("enterprise-secret"));
        assertEquals(raw, auth.decryptSecret(enc));
        assertEquals("sk-l...3210", OutboundUrlGuard.maskSecretHint(raw));
    }
}
