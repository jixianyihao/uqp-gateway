package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobCodeExporterTest
{
    @Test
    void exportsYamlJsonAndAirflowPythonWithDagEdges()
    {
        Map<String, Object> job = Map.ofEntries(
                entry("id", "job-100"),
                entry("name", "Daily Sales ETL"),
                entry("description", "Aggregates daily sales"),
                entry("enabled", true),
                entry("scheduleCron", "0 2 * * *"),
                entry("timezone", "Asia/Shanghai"),
                entry("maxRetries", 2),
                entry("timeoutSec", 600),
                entry("maxConcurrentRuns", 1),
                entry("queueEnabled", true),
                entry("tags", WorkspaceJson.tryParse("[\"sales\",\"tier1\"]")),
                entry("parameters", WorkspaceJson.tryParse("{\"region\":\"east\"}")),
                entry("tasks", WorkspaceJson.tryParse("""
                        [
                          {"taskKey":"extract_orders","name":"Extract","engine":"TRINO","sql":"SELECT 1","dependsOn":[]},
                          {"taskKey":"build_mart","name":"Build Mart","engine":"SPARK","sql":"SELECT 2","dependsOn":["extract_orders"]}
                        ]
                        """)));

        Map<String, Object> yaml = JobCodeExporter.export(job, "yaml");
        assertEquals("yaml", yaml.get("format"));
        assertTrue(String.valueOf(yaml.get("code")).contains("kind: \"LakehouseJob\""));
        assertTrue(String.valueOf(yaml.get("code")).contains("taskKey: \"extract_orders\""));
        assertTrue(String.valueOf(yaml.get("code")).contains("region: \"east\""));

        Map<String, Object> json = JobCodeExporter.export(job, "json");
        assertEquals("json", json.get("format"));
        assertTrue(String.valueOf(json.get("code")).contains("\"maxConcurrentRuns\" : 1"));

        Map<String, Object> py = JobCodeExporter.export(job, "airflow");
        assertEquals("airflow", py.get("format"));
        String pyCode = String.valueOf(py.get("code"));
        assertTrue(pyCode.contains("from airflow.sdk import DAG"));
        assertTrue(pyCode.contains("t_extract_orders >> t_build_mart"));
        assertTrue(pyCode.contains("schedule=CronTriggerTimetable(\"0 2 * * *\", timezone=\"Asia/Shanghai\")"));
        assertTrue(List.of("daily_sales_etl_dag.py").contains(py.get("filename")));
    }
}
