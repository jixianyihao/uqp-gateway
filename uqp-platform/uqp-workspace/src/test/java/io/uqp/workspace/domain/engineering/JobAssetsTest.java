package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.ScheduledRunRegistry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JobAssetsTest
{
    @Test
    void validatesTenantScopedUrisSelfLoopsAndScheduleConsistency()
    {
        ObjectNode cfg = WorkspaceJson.MAPPER.createObjectNode();
        cfg.put("type", "TABLE_UPDATE");
        cfg.put("assetLogic", "ALL");
        cfg.putArray("assetInputs").add("ICEBERG.ODS.ORDERS").add("iceberg.ods.customers").add("iceberg.ods.orders");
        cfg.putArray("assetOutputs").add("iceberg.dwd.order_fact");

        JobAssets.Spec spec = JobAssets.parse(cfg);
        assertTrue(spec.hasAssets());
        assertTrue(spec.hasAssetTrigger());
        assertEquals(List.of("iceberg.ods.customers", "iceberg.ods.orders"), spec.inputs());
        assertEquals(List.of("iceberg.dwd.order_fact"), spec.outputs());
        assertEquals(List.of("uqp://sales/table/iceberg.ods.customers", "uqp://sales/table/iceberg.ods.orders"),
                spec.inputUris("sales"));
        assertEquals(List.of("uqp://sales/table/iceberg.dwd.order_fact"), spec.outputUris("sales"));

        // Pure TABLE_UPDATE rejects cron; CRON_OR_TABLE_UPDATE requires cron
        JobAssets.validateWithSchedule(spec, "");
        assertEquals("INVALID_JOB_ASSETS", assertThrows(WorkspaceApiException.class,
                () -> JobAssets.validateWithSchedule(spec, "0 2 * * *")).code());

        ObjectNode hybrid = cfg.deepCopy().put("type", "CRON_OR_TABLE_UPDATE");
        JobAssets.Spec hybridSpec = JobAssets.parse(hybrid);
        JobAssets.validateWithSchedule(hybridSpec, "0 2 * * *");
        assertEquals("INVALID_JOB_ASSETS", assertThrows(WorkspaceApiException.class,
                () -> JobAssets.validateWithSchedule(hybridSpec, "")).code());

        // Self-loop rejected
        ObjectNode loop = cfg.deepCopy();
        loop.withArray("assetOutputs").add("iceberg.ods.orders");
        assertEquals("INVALID_JOB_ASSETS", assertThrows(WorkspaceApiException.class,
                () -> JobAssets.parse(loop)).code());

        // Invalid FQN rejected
        ObjectNode badFqn = cfg.deepCopy();
        badFqn.withArray("assetInputs").add("iceberg.ods.orders; DROP TABLE x");
        assertEquals("INVALID_JOB_ASSETS", assertThrows(WorkspaceApiException.class,
                () -> JobAssets.parse(badFqn)).code());
    }

    @Test
    void etlReleaseHashPreservesLegacyDefaultAndFreezesAssetConfig()
    {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("tenantId", "sales");
        job.put("id", "job-1");
        job.put("projectId", "p1");
        job.put("scheduleCron", "");
        job.put("timezone", "Asia/Shanghai");
        job.put("timeoutSec", 300);
        job.put("maxRetries", 0);
        job.put("tasks", List.of(Map.of("name", "t1", "sql", "SELECT 1", "engine", "TRINO", "readOnly", true)));

        String legacyHash = EtlRelease.definitionHash(job);
        job.put("triggerConfig", Map.of());
        assertEquals(legacyHash, EtlRelease.definitionHash(job));

        job.put("triggerConfig", Map.of(
                "type", "TABLE_UPDATE",
                "assetInputs", List.of("iceberg.ods.orders"),
                "assetLogic", "ALL",
                "assetOutputs", List.of("iceberg.dwd.order_fact")));
        assertNotEquals(legacyHash, EtlRelease.definitionHash(job));
    }

    @Test
    void hostedRunSyncAndScheduledRunRegistryRecognizeAssetTriggeredRuns()
    {
        String dag = "uqp_" + "a".repeat(32);
        String sourceRunId = "asset_triggered__2026-12-19T08:00:00+00:00";
        ObjectNode row = WorkspaceJson.MAPPER.createObjectNode()
                .put("dag_id", dag)
                .put("dag_run_id", sourceRunId)
                .put("run_type", "asset_triggered")
                .put("triggered_by", "asset")
                .put("state", "success")
                .put("start_date", "2026-12-19T08:00:01Z")
                .put("logical_date", "2026-12-19T08:00:00Z")
                .putNull("data_interval_end")
                .put("end_date", "2026-12-19T08:00:20Z");
        row.putObject("conf");

        HostedRunSync.Run parsed = HostedRunSync.validate(dag, row);
        assertNotNull(parsed);
        assertEquals("ASSET", parsed.triggerType());
        assertEquals("SUCCEEDED", parsed.status());
        assertEquals(19_000L, parsed.duration());

        String wsRunId = ScheduledRunRegistry.workspaceRunId("sales", "job-1", sourceRunId);
        assertTrue(ScheduledRunRegistry.matches("sales", "job-1", wsRunId, sourceRunId));
    }

    @Test
    void codeExporterGeneratesAirflow3AssetScheduleAndOutlets()
    {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("id", "job-lego");
        job.put("tenantId", "sales");
        job.put("name", "Order Fact Builder");
        job.put("scheduleCron", "0 6 * * *");
        job.put("timezone", "Asia/Shanghai");
        job.put("maxRetries", 1);
        job.put("timeoutSec", 300);
        job.put("maxConcurrentRuns", 2);
        job.put("triggerConfig", Map.of(
                "type", "CRON_OR_TABLE_UPDATE",
                "assetInputs", List.of("iceberg.ods.orders", "iceberg.ods.customers"),
                "assetLogic", "ALL",
                "assetOutputs", List.of("iceberg.dwd.order_fact")));
        job.put("tasks", List.of(Map.of("taskKey", "build", "dependsOn", List.of(), "engine", "TRINO", "sql", "SELECT 1")));

        String py = String.valueOf(JobCodeExporter.export(job, "airflow").get("code"));
        assertTrue(py.contains("from airflow.sdk import Asset, DAG"));
        assertTrue(py.contains("from airflow.timetables.assets import AssetOrTimeSchedule"));
        assertTrue(py.contains("Asset(\"uqp://sales/table/iceberg.ods.customers\") & Asset(\"uqp://sales/table/iceberg.ods.orders\")"));
        assertTrue(py.contains("AssetOrTimeSchedule("));
        assertTrue(py.contains("OUTPUT_ASSETS = [Asset(\"uqp://sales/table/iceberg.dwd.order_fact\")]"));
        assertTrue(py.contains("emit_uqp_assets = EmptyOperator("));
        assertTrue(py.contains("t_build >> emit_uqp_assets"));
    }
}
