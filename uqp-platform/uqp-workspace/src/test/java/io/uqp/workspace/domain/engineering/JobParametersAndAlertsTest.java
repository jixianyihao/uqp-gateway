package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitDagFile;
import io.uqp.workspace.support.OutboundUrlGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class JobParametersAndAlertsTest
{
    @AfterEach
    void resetAllowlist()
    {
        OutboundUrlGuard.configureAllowlist(Set.of());
    }

    @Test
    void jobParametersValidateKeysValuesAndSafeSqlLexing()
    {
        ObjectNode valid = WorkspaceJson.MAPPER.createObjectNode()
                .put("region", "cn-east")
                .put("min_rows", "100");
        Map<String, String> params = JobParameters.normalize(valid);
        assertEquals(Map.of("min_rows", "100", "region", "cn-east"), params);

        // Literal escaping + numeric unquoted + comments preserved verbatim
        String sql = "-- comment '${region}'\nSELECT * FROM lake.sales.orders WHERE region = '${region}' AND qty >= ${min_rows}";
        String bound = JobParameters.bind(sql, Map.of("region", "o'hare", "min_rows", "250"));
        assertTrue(bound.contains("-- comment '${region}'"));
        assertTrue(bound.contains("region = 'o''hare'"));
        assertTrue(bound.contains("qty >=  250 "));

        // Reject forbidden keys, Jinja markers, control chars, identifier interpolation, and unquoted non-numbers
        for (String badKey : List.of("business_date", "token", "Authorization", "123bad", "has-dash")) {
            ObjectNode node = WorkspaceJson.MAPPER.createObjectNode().put(badKey, "ok");
            assertEquals("INVALID_JOB_PARAMETERS", assertThrows(WorkspaceApiException.class,
                    () -> JobParameters.normalize(node)).code(), badKey);
        }
        for (String badVal : List.of("{{ ds }}", "{% if %}", "${other}", "line1\nline2")) {
            ObjectNode node = WorkspaceJson.MAPPER.createObjectNode().put("region", badVal);
            assertEquals("INVALID_JOB_PARAMETERS", assertThrows(WorkspaceApiException.class,
                    () -> JobParameters.normalize(node)).code(), badVal);
        }
        assertThrows(WorkspaceApiException.class,
                () -> JobParameters.bind("SELECT * FROM \"${region}\"", params));
        assertThrows(WorkspaceApiException.class,
                () -> JobParameters.bind("SELECT * FROM t WHERE r = ${region}", params));
        assertThrows(WorkspaceApiException.class,
                () -> JobParameters.bind("SELECT * FROM t WHERE r = 'pre_${region}'", params));

        // Runtime overrides only permitted for declared keys
        ObjectNode override = WorkspaceJson.MAPPER.createObjectNode().put("region", "cn-north");
        assertEquals("cn-north", JobParameters.mergeOverrides(params, override).get("region"));
        ObjectNode undeclared = WorkspaceJson.MAPPER.createObjectNode().put("extra", "x");
        assertEquals("INVALID_JOB_PARAMETERS", assertThrows(WorkspaceApiException.class,
                () -> JobParameters.mergeOverrides(params, undeclared)).code());
    }

    @Test
    void etlReleaseAndGitDagFileCarryCustomConcurrencyAndParametersWithoutBreakingLegacyDefaults()
    {
        Map<String, Object> baseJob = new LinkedHashMap<>();
        baseJob.put("tenantId", "sales");
        baseJob.put("id", "job-1");
        baseJob.put("projectId", "p1");
        baseJob.put("scheduleCron", "0 2 * * *");
        baseJob.put("timezone", "Asia/Shanghai");
        baseJob.put("timeoutSec", 300);
        baseJob.put("maxRetries", 1);
        baseJob.put("tasks", List.of(Map.of("name", "t1", "sql", "SELECT 1", "engine", "TRINO", "readOnly", true)));

        String legacyHash = EtlRelease.definitionHash(baseJob);
        baseJob.put("maxConcurrentRuns", 1);
        baseJob.put("parameters", Map.of());
        assertEquals(legacyHash, EtlRelease.definitionHash(baseJob), "Default maxConcurrentRuns=1 and empty parameters must preserve legacy hash");

        baseJob.put("maxConcurrentRuns", 4);
        assertNotEquals(legacyHash, EtlRelease.definitionHash(baseJob));

        baseJob.put("parameters", Map.of("region", "cn-east"));
        String paramHash = EtlRelease.definitionHash(baseJob);
        assertNotEquals(legacyHash, paramHash);

        ObjectNode plan = WorkspaceJson.MAPPER.createObjectNode()
                .put("version", "uqp.etl.v1")
                .put("dagId", "uqp_sales")
                .put("runnerDagId", "enterprise_runner")
                .put("tenant", "sales")
                .put("projectId", "p1")
                .put("jobId", "job-1")
                .put("servicePrincipalId", "sp1")
                .put("servicePrincipalClientId", "sales.batch")
                .put("timezone", "Asia/Shanghai")
                .put("scheduleCron", "0 2 * * *")
                .put("maxRetries", 1)
                .put("timeoutSec", 300)
                .put("maxConcurrentRuns", 4);
        plan.putObject("parameters").put("region", "cn-east").put("limit", "50");
        plan.putArray("tasks").addObject()
                .put("name", "daily")
                .put("sql", "SELECT * FROM orders WHERE region = '${region}' LIMIT ${limit}")
                .put("engine", "TRINO")
                .put("readOnly", true)
                .put("cid", "10")
                .put("catalog", "lake")
                .put("schema", "sales")
                .put("queryId", "");

        String py = GitDagFile.render(plan, "ab".repeat(32), "apr1");
        assertTrue(py.contains("max_active_runs=_RELEASE[\"maxConcurrentRuns\"]"));
        assertTrue(py.contains("def _bind_params("));
        assertTrue(py.contains("def _bind_sql_params("));
    }

    @Test
    void codeExporterProducesAirflow3TimetableParamsAndAssetPipelineDagWithRedactedWebhook()
    {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("id", "job-9");
        job.put("name", "Daily Sales ETL");
        job.put("scheduleCron", "0 3 * * *");
        job.put("timezone", "Asia/Shanghai");
        job.put("maxRetries", 2);
        job.put("timeoutSec", 600);
        job.put("maxConcurrentRuns", 3);
        job.put("parameters", Map.of("region", "cn-east"));
        job.put("notifications", Map.of("webhookUrl", "https://hooks.corp.example/send?access_token=TOP_SECRET_123", "onFailure", true));
        job.put("tasks", List.of(Map.of("taskKey", "extract", "dependsOn", List.of(), "engine", "TRINO", "sql", "SELECT 1")));

        Map<String, Object> yaml = JobCodeExporter.export(job, "yaml");
        String yamlCode = String.valueOf(yaml.get("code"));
        assertFalse(yamlCode.contains("TOP_SECRET_123"), "Webhook query secret must never leak into exported YAML");
        assertTrue(yamlCode.contains("https://hooks.corp.example/***"));

        Map<String, Object> airflow = JobCodeExporter.export(job, "airflow");
        String py = String.valueOf(airflow.get("code"));
        assertTrue(py.contains("CronTriggerTimetable(\"0 3 * * *\", timezone=\"Asia/Shanghai\")"));
        assertTrue(py.contains("max_active_runs=3"));
        assertTrue(py.contains("\"region\": \"cn-east\""));

        Map<String, Object> pipe = new LinkedHashMap<>();
        pipe.put("id", "ing-1");
        pipe.put("tenantId", "sales");
        pipe.put("name", "Orders MySQL Sync");
        pipe.put("connectorType", "MYSQL_SYNC");
        pipe.put("targetEngine", "TRINO");
        pipe.put("targetCatalog", "iceberg");
        pipe.put("targetSchema", "ods");
        pipe.put("targetTable", "orders");
        pipe.put("scheduleCron", "*/30 * * * *");
        pipe.put("servicePrincipalId", "sp-ingest");
        Map<String, Object> pipeExport = JobCodeExporter.exportPipeline(pipe, "airflow");
        String pipePy = String.valueOf(pipeExport.get("code"));
        assertTrue(pipePy.contains("from airflow.sdk import Asset, DAG"));
        assertTrue(pipePy.contains("Asset(\"uqp://sales/table/iceberg.ods.orders\")"));
        assertTrue(pipePy.contains("outlets=[TARGET_ASSET]"));
        assertTrue(pipePy.contains("sp-ingest"));
    }

    @Test
    void notificationDispatcherBlocksSsrfAndDeliversVerifiedWebhookPayloads()
            throws Exception
    {
        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/alert", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            received.add(new String(body, StandardCharsets.UTF_8));
            ex.sendResponseHeaders(200, 0);
            ex.close();
            latch.countDown();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/alert?token=DO_NOT_LOG";
            // Without allowlist, loopback is strictly blocked by OutboundUrlGuard
            assertEquals("SSRF_BLOCKED", assertThrows(WorkspaceApiException.class,
                    () -> OutboundUrlGuard.validate(url)).code());

            // With allowlist, payload is delivered with sanitized content (zero SQL/tokens)
            OutboundUrlGuard.configureAllowlist(Set.of("127.0.0.1"));
            Map<String, Object> payload = JobNotificationDispatcher.buildPayload(
                    JobNotificationDispatcher.EVENT_FAILED, "t1", "job-1", "核心日报", "run-1",
                    "FAILED", "SCHEDULED", "AIRFLOW3", 615_000L, 600);
            assertEquals("JOB_RUN_FAILED", payload.get("event"));
            assertEquals(600, payload.get("durationThresholdSec"));
            assertTrue(String.valueOf(payload.get("text")).contains("核心日报"));

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            var req = java.net.http.HttpRequest.newBuilder(OutboundUrlGuard.validate(url))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(payload)))
                    .build();
            var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals(1, received.size());
            JsonNode delivered = WorkspaceJson.MAPPER.readTree(received.getFirst());
            assertEquals("AIRFLOW3", delivered.path("scheduler").asText());
            assertFalse(received.getFirst().contains("DO_NOT_LOG"));
        }
        finally {
            server.stop(0);
        }
    }
}
