package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Exports a UQP Workspace Job definition into declarative YAML, JSON, or an Airflow 3.4.1 DAG Python skeleton
 * (matching Databricks "View as code" without embedding any secrets or personal tokens).
 */
public final class JobCodeExporter
{
    private JobCodeExporter() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> export(Map<String, Object> rawJob, String format)
    {
        Map<String, Object> job = WorkspaceJson.MAPPER.convertValue(rawJob, LinkedHashMap.class);
        String fmt = (format == null || format.isBlank()) ? "yaml" : format.trim().toLowerCase(Locale.ROOT);
        String code = switch (fmt) {
            case "yaml", "yml" -> toYaml(job);
            case "json" -> toPrettyJson(job);
            case "airflow", "python" -> toAirflowPython(job);
            default -> throw WorkspaceApiException.badRequest("INVALID_FORMAT", "format 仅支持 yaml / json / airflow");
        };
        String filename = sanitizeSlug(String.valueOf(job.getOrDefault("name", "uqp_job")))
                + switch (fmt) {
                    case "json" -> ".json";
                    case "airflow", "python" -> "_dag.py";
                    default -> ".yaml";
                };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", "python".equals(fmt) ? "airflow" : ("yml".equals(fmt) ? "yaml" : fmt));
        out.put("filename", filename);
        out.put("code", code);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> exportPipeline(Map<String, Object> rawPipeline, String format)
    {
        Map<String, Object> pipe = WorkspaceJson.MAPPER.convertValue(rawPipeline, LinkedHashMap.class);
        String fmt = (format == null || format.isBlank()) ? "airflow" : format.trim().toLowerCase(Locale.ROOT);
        String code = switch (fmt) {
            case "yaml", "yml" -> {
                StringBuilder sb = new StringBuilder("# UQP Ingestion Pipeline Declarative Spec\n");
                writeYamlMap(sb, portablePipelineSpec(pipe), 0);
                yield sb.toString();
            }
            case "json" -> {
                try {
                    yield WorkspaceJson.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(portablePipelineSpec(pipe));
                }
                catch (Exception e) {
                    yield WorkspaceJson.write(portablePipelineSpec(pipe));
                }
            }
            case "airflow", "python" -> toAirflowPipelinePython(pipe);
            default -> throw WorkspaceApiException.badRequest("INVALID_FORMAT", "format 仅支持 yaml / json / airflow");
        };
        String filename = sanitizeSlug(String.valueOf(pipe.getOrDefault("name", "uqp_pipeline")))
                + switch (fmt) {
                    case "json" -> ".json";
                    case "airflow", "python" -> "_pipeline_dag.py";
                    default -> ".yaml";
                };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", "python".equals(fmt) ? "airflow" : ("yml".equals(fmt) ? "yaml" : fmt));
        out.put("filename", filename);
        out.put("code", code);
        return out;
    }

    static String toPrettyJson(Map<String, Object> job)
    {
        try {
            return WorkspaceJson.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(portableSpec(job));
        }
        catch (Exception e) {
            return WorkspaceJson.write(portableSpec(job));
        }
    }

    static String toYaml(Map<String, Object> job)
    {
        Map<String, Object> spec = portableSpec(job);
        StringBuilder sb = new StringBuilder();
        sb.append("# UQP Lakehouse Job Declarative Bundle\n");
        writeYamlMap(sb, spec, 0);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    static String toAirflowPython(Map<String, Object> job)
    {
        String tenant = String.valueOf(job.getOrDefault("tenantId", "default")).trim().toLowerCase(Locale.ROOT);
        if (tenant.isEmpty()) tenant = "default";
        String jobId = String.valueOf(job.getOrDefault("id", "job"));
        String name = String.valueOf(job.getOrDefault("name", "uqp_job"));
        String dagId = "uqp_" + sanitizeSlug(name);
        String cron = String.valueOf(job.getOrDefault("scheduleCron", "")).trim();
        String tz = String.valueOf(job.getOrDefault("timezone", "Asia/Shanghai")).trim();
        int retries = job.get("maxRetries") instanceof Number n ? n.intValue() : 0;
        int timeoutSec = job.get("timeoutSec") instanceof Number n ? n.intValue() : 300;
        int maxConc = job.get("maxConcurrentRuns") instanceof Number n ? Math.max(1, Math.min(20, n.intValue())) : 1;
        Map<String, Object> params = job.get("parameters") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        List<Map<String, Object>> tasks = job.get("tasks") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
        JobAssets.Spec assets = JobAssets.Spec.EMPTY;
        try {
            assets = JobAssets.fromObject(job.get("triggerConfig"));
        }
        catch (RuntimeException ignored) {}
        boolean hasAssetInputs = !assets.inputs().isEmpty();
        boolean hasAssetOutputs = !assets.outputs().isEmpty();
        boolean hasHybrid = hasAssetInputs && !cron.isEmpty();
        boolean hasCronTimetable = !cron.isEmpty() && !cron.startsWith("@");

        StringBuilder sb = new StringBuilder();
        sb.append("\"\"\"Auto-exported UQP Airflow 3.4.1 DAG definition (zero personal credentials).\"\"\"\n");
        sb.append("from datetime import timedelta\n");
        sb.append("import pendulum\n");
        sb.append(assets.hasAssets() ? "from airflow.sdk import Asset, DAG\n" : "from airflow.sdk import DAG\n");
        if (hasCronTimetable || hasHybrid) {
            sb.append("from airflow.timetables.trigger import CronTriggerTimetable\n");
        }
        if (hasHybrid) {
            sb.append("from airflow.timetables.assets import AssetOrTimeSchedule\n");
        }
        if (hasAssetOutputs) {
            sb.append("from airflow.providers.standard.operators.empty import EmptyOperator\n");
        }
        sb.append("from airflow.providers.standard.operators.python import PythonOperator\n\n");

        if (hasAssetInputs) {
            List<String> uris = assets.inputUris(tenant);
            String op = JobAssets.LOGIC_ANY.equals(assets.logic()) ? " | " : " & ";
            String expr = String.join(op, uris.stream().map(u -> "Asset(" + pyQuote(u) + ")").toList());
            sb.append("INPUT_ASSETS = ").append(uris.size() > 1 ? "(" + expr + ")" : expr).append("\n");
        }
        if (hasAssetOutputs) {
            List<String> uris = assets.outputUris(tenant);
            sb.append("OUTPUT_ASSETS = [").append(String.join(", ", uris.stream().map(u -> "Asset(" + pyQuote(u) + ")").toList())).append("]\n");
        }
        if (assets.hasAssets()) {
            sb.append("\n");
        }

        sb.append("def run_uqp_task(task_key: str, engine: str, sql: str, **context):\n");
        sb.append("    # Dispatched via tenant SERVICE_PRINCIPAL configured in Airflow Connections\n");
        sb.append("    params = context.get(\"params\") or {}\n");
        sb.append("    print(f\"Executing UQP task={task_key} engine={engine} params={sorted(params.keys())}\")\n\n");
        sb.append("with DAG(\n");
        sb.append("    dag_id=").append(pyQuote(dagId)).append(",\n");
        sb.append("    description=").append(pyQuote(name + " (" + jobId + ")")).append(",\n");
        if (hasHybrid) {
            sb.append("    schedule=AssetOrTimeSchedule(timetable=CronTriggerTimetable(").append(pyQuote(cron))
                    .append(", timezone=").append(pyQuote(tz)).append("), assets=INPUT_ASSETS),\n");
        }
        else if (hasAssetInputs) {
            sb.append("    schedule=INPUT_ASSETS,\n");
        }
        else if (hasCronTimetable) {
            sb.append("    schedule=CronTriggerTimetable(").append(pyQuote(cron)).append(", timezone=").append(pyQuote(tz)).append("),\n");
        }
        else {
            sb.append("    schedule=").append(cron.isEmpty() ? "None" : pyQuote(cron)).append(",\n");
        }
        sb.append("    start_date=pendulum.datetime(2026, 1, 1, tz=").append(pyQuote(tz)).append("),\n");
        sb.append("    catchup=False,\n");
        sb.append("    max_active_runs=").append(maxConc).append(",\n");
        sb.append("    dagrun_timeout=timedelta(seconds=").append(timeoutSec).append("),\n");
        if (!params.isEmpty()) {
            sb.append("    params={\n");
            for (var e : params.entrySet()) {
                sb.append("        ").append(pyQuote(String.valueOf(e.getKey()))).append(": ")
                        .append(pyQuote(String.valueOf(e.getValue()))).append(",\n");
            }
            sb.append("    },\n");
        }
        sb.append("    default_args={\n");
        sb.append("        \"retries\": ").append(retries).append(",\n");
        sb.append("        \"execution_timeout\": timedelta(seconds=").append(timeoutSec).append("),\n");
        sb.append("    },\n");
        sb.append("    tags=[\"uqp\", ").append(pyQuote(tz)).append("],\n");
        sb.append(") as dag:\n");

        if (tasks.isEmpty()) {
            sb.append("    pass\n");
            return sb.toString();
        }

        List<String> keys = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            Map<String, Object> t = tasks.get(i);
            String key = t.get("taskKey") != null && !String.valueOf(t.get("taskKey")).isBlank()
                    ? String.valueOf(t.get("taskKey"))
                    : "task_" + (i + 1);
            keys.add(key);
            String varName = "t_" + sanitizeSlug(key);
            String engine = String.valueOf(t.getOrDefault("engine", "TRINO"));
            String sql = String.valueOf(t.getOrDefault("sql", ""));
            sb.append("    ").append(varName).append(" = PythonOperator(\n");
            sb.append("        task_id=").append(pyQuote(key)).append(",\n");
            sb.append("        python_callable=run_uqp_task,\n");
            sb.append("        op_kwargs={\"task_key\": ").append(pyQuote(key))
                    .append(", \"engine\": ").append(pyQuote(engine))
                    .append(", \"sql\": ").append(pyQuote(sql)).append("},\n");
            sb.append("    )\n");
        }

        sb.append("\n");
        boolean anyExplicit = tasks.stream().anyMatch(t -> t.containsKey("dependsOn"));
        java.util.Set<String> hasChildren = new java.util.HashSet<>();
        if (anyExplicit) {
            for (int i = 0; i < tasks.size(); i++) {
                String childVar = "t_" + sanitizeSlug(keys.get(i));
                Object deps = tasks.get(i).get("dependsOn");
                if (deps instanceof List<?> list) {
                    for (Object dep : list) {
                        String parentKey = String.valueOf(dep);
                        hasChildren.add(parentKey);
                        String parentVar = "t_" + sanitizeSlug(parentKey);
                        sb.append("    ").append(parentVar).append(" >> ").append(childVar).append("\n");
                    }
                }
            }
        }
        else {
            for (int i = 1; i < keys.size(); i++) {
                hasChildren.add(keys.get(i - 1));
                sb.append("    t_").append(sanitizeSlug(keys.get(i - 1)))
                        .append(" >> t_").append(sanitizeSlug(keys.get(i))).append("\n");
            }
        }
        if (hasAssetOutputs) {
            sb.append("    emit_uqp_assets = EmptyOperator(\n");
            sb.append("        task_id=\"emit_uqp_assets\",\n");
            sb.append("        trigger_rule=\"all_success\",\n");
            sb.append("        outlets=OUTPUT_ASSETS,\n");
            sb.append("    )\n");
            for (String key : keys) {
                if (!hasChildren.contains(key)) {
                    sb.append("    t_").append(sanitizeSlug(key)).append(" >> emit_uqp_assets\n");
                }
            }
        }
        return sb.toString();
    }

    private static String toAirflowPipelinePython(Map<String, Object> pipe)
    {
        String tenant = String.valueOf(pipe.getOrDefault("tenantId", "default")).trim().toLowerCase(Locale.ROOT);
        if (tenant.isEmpty()) tenant = "default";
        String pipeId = String.valueOf(pipe.getOrDefault("id", "ing"));
        String name = String.valueOf(pipe.getOrDefault("name", "uqp_pipeline"));
        String dagId = "uqp_ing_" + sanitizeSlug(name);
        String connector = String.valueOf(pipe.getOrDefault("connectorType", "MYSQL_SYNC"));
        String catalog = String.valueOf(pipe.getOrDefault("targetCatalog", "")).trim();
        String schema = String.valueOf(pipe.getOrDefault("targetSchema", "")).trim();
        String table = String.valueOf(pipe.getOrDefault("targetTable", "")).trim();
        String cron = String.valueOf(pipe.getOrDefault("scheduleCron", "")).trim();
        String spId = String.valueOf(pipe.getOrDefault("servicePrincipalId", "")).trim();
        String fqn = String.join(".", java.util.stream.Stream.of(catalog, schema, table).filter(s -> !s.isBlank()).toList())
                .toLowerCase(Locale.ROOT);
        String assetUri = "uqp://" + tenant + "/table/" + (fqn.isEmpty() ? sanitizeSlug(pipeId) : fqn);
        boolean hasCronTimetable = !cron.isEmpty() && !cron.startsWith("@");

        StringBuilder sb = new StringBuilder();
        sb.append("\"\"\"Auto-exported UQP Airflow 3.4.1 Asset-Aware Ingestion DAG (zero credentials).\"\"\"\n");
        sb.append("from datetime import timedelta\n");
        sb.append("import pendulum\n");
        sb.append("from airflow.sdk import Asset, DAG\n");
        if (hasCronTimetable) {
            sb.append("from airflow.timetables.trigger import CronTriggerTimetable\n");
        }
        sb.append("from airflow.providers.standard.operators.python import PythonOperator\n\n");
        sb.append("TARGET_ASSET = Asset(").append(pyQuote(assetUri)).append(")\n\n");
        sb.append("def run_uqp_ingestion(pipeline_id: str, connector: str, target_table: str, **context):\n");
        sb.append("    # Execute connector via tenant SERVICE_PRINCIPAL=").append(spId.isEmpty() ? "<bind-service-principal>" : spId).append("\n");
        sb.append("    print(f\"Ingesting pipeline={pipeline_id} connector={connector} target={target_table}\")\n\n");
        sb.append("with DAG(\n");
        sb.append("    dag_id=").append(pyQuote(dagId)).append(",\n");
        sb.append("    description=").append(pyQuote(name + " (" + pipeId + ")")).append(",\n");
        if (hasCronTimetable) {
            sb.append("    schedule=CronTriggerTimetable(").append(pyQuote(cron)).append(", timezone=\"Asia/Shanghai\"),\n");
        }
        else {
            sb.append("    schedule=").append(cron.isEmpty() ? "None" : pyQuote(cron)).append(",\n");
        }
        sb.append("    start_date=pendulum.datetime(2026, 1, 1, tz=\"Asia/Shanghai\"),\n");
        sb.append("    catchup=False,\n");
        sb.append("    max_active_runs=1,\n");
        sb.append("    dagrun_timeout=timedelta(seconds=1800),\n");
        sb.append("    tags=[\"uqp\", \"ingestion\", ").append(pyQuote(connector.toLowerCase(Locale.ROOT))).append("],\n");
        sb.append(") as dag:\n");
        sb.append("    ingest = PythonOperator(\n");
        sb.append("        task_id=\"run_ingestion\",\n");
        sb.append("        python_callable=run_uqp_ingestion,\n");
        sb.append("        op_kwargs={\"pipeline_id\": ").append(pyQuote(pipeId))
                .append(", \"connector\": ").append(pyQuote(connector))
                .append(", \"target_table\": ").append(pyQuote(fqn)).append("},\n");
        sb.append("        outlets=[TARGET_ASSET],\n");
        sb.append("    )\n");
        return sb.toString();
    }

    private static Map<String, Object> portablePipelineSpec(Map<String, Object> pipe)
    {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("apiVersion", "uqp.io/v1");
        spec.put("kind", "IngestionPipeline");
        spec.put("id", pipe.get("id"));
        spec.put("name", pipe.get("name"));
        spec.put("description", pipe.getOrDefault("description", ""));
        spec.put("connectorType", pipe.get("connectorType"));
        spec.put("targetEngine", pipe.get("targetEngine"));
        spec.put("targetCatalog", pipe.getOrDefault("targetCatalog", ""));
        spec.put("targetSchema", pipe.getOrDefault("targetSchema", ""));
        spec.put("targetTable", pipe.getOrDefault("targetTable", ""));
        spec.put("scheduleCron", pipe.getOrDefault("scheduleCron", ""));
        spec.put("servicePrincipalId", pipe.get("servicePrincipalId"));
        spec.put("approvedApprovalId", pipe.get("approvedApprovalId"));
        return spec;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> redactedNotifications(Object raw)
    {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (var e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            if ("webhookUrl".equals(key) && e.getValue() != null) {
                String url = String.valueOf(e.getValue()).trim();
                copy.put(key, redactWebhookUrl(url));
            }
            else {
                copy.put(key, e.getValue());
            }
        }
        return copy;
    }

    private static String redactWebhookUrl(String url)
    {
        if (url.isEmpty()) return "";
        try {
            var uri = java.net.URI.create(url);
            if (uri.getScheme() != null && uri.getHost() != null) {
                int port = uri.getPort();
                return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "") + "/***";
            }
        }
        catch (IllegalArgumentException ignored) {}
        return "***";
    }

    private static Map<String, Object> portableSpec(Map<String, Object> job)
    {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("apiVersion", "uqp.io/v1");
        spec.put("kind", "LakehouseJob");
        spec.put("id", job.get("id"));
        spec.put("name", job.get("name"));
        spec.put("description", job.getOrDefault("description", ""));
        spec.put("enabled", job.getOrDefault("enabled", true));
        spec.put("scheduleCron", job.getOrDefault("scheduleCron", ""));
        spec.put("timezone", job.getOrDefault("timezone", "Asia/Shanghai"));
        spec.put("maxRetries", job.getOrDefault("maxRetries", 0));
        spec.put("timeoutSec", job.getOrDefault("timeoutSec", 300));
        spec.put("maxConcurrentRuns", job.getOrDefault("maxConcurrentRuns", 1));
        spec.put("queueEnabled", job.getOrDefault("queueEnabled", true));
        if (job.get("durationThresholdSec") != null) {
            spec.put("durationThresholdSec", job.get("durationThresholdSec"));
        }
        spec.put("servicePrincipalId", job.get("servicePrincipalId"));
        spec.put("tags", job.getOrDefault("tags", List.of()));
        spec.put("parameters", job.getOrDefault("parameters", Map.of()));
        spec.put("notifications", redactedNotifications(job.get("notifications")));
        spec.put("triggerConfig", job.getOrDefault("triggerConfig", Map.of()));
        spec.put("tasks", job.getOrDefault("tasks", List.of()));
        return spec;
    }

    @SuppressWarnings("unchecked")
    private static void writeYamlMap(StringBuilder sb, Map<String, Object> map, int indent)
    {
        String pad = "  ".repeat(indent);
        for (var e : map.entrySet()) {
            sb.append(pad).append(e.getKey()).append(":");
            Object v = e.getValue();
            if (v == null) {
                sb.append(" null\n");
            }
            else if (v instanceof Map<?, ?> sub) {
                if (sub.isEmpty()) {
                    sb.append(" {}\n");
                }
                else {
                    sb.append("\n");
                    writeYamlMap(sb, (Map<String, Object>) sub, indent + 1);
                }
            }
            else if (v instanceof List<?> list) {
                if (list.isEmpty()) {
                    sb.append(" []\n");
                }
                else {
                    sb.append("\n");
                    writeYamlList(sb, list, indent + 1);
                }
            }
            else {
                sb.append(" ").append(yamlScalar(v, indent + 1)).append("\n");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void writeYamlList(StringBuilder sb, List<?> list, int indent)
    {
        String pad = "  ".repeat(indent);
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && !m.isEmpty()) {
                boolean first = true;
                for (var e : ((Map<String, Object>) m).entrySet()) {
                    sb.append(first ? pad + "- " : pad + "  ").append(e.getKey()).append(":");
                    first = false;
                    Object v = e.getValue();
                    if (v instanceof Map<?, ?> sub && !sub.isEmpty()) {
                        sb.append("\n");
                        writeYamlMap(sb, (Map<String, Object>) sub, indent + 2);
                    }
                    else if (v instanceof List<?> subList && !subList.isEmpty()) {
                        sb.append("\n");
                        writeYamlList(sb, subList, indent + 2);
                    }
                    else if (v instanceof List<?>) {
                        sb.append(" []\n");
                    }
                    else if (v instanceof Map<?, ?>) {
                        sb.append(" {}\n");
                    }
                    else {
                        sb.append(" ").append(yamlScalar(v, indent + 2)).append("\n");
                    }
                }
            }
            else {
                sb.append(pad).append("- ").append(yamlScalar(item, indent + 1)).append("\n");
            }
        }
    }

    private static String yamlScalar(Object v, int blockIndent)
    {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        String s = String.valueOf(v);
        if (s.contains("\n")) {
            String pad = "  ".repeat(blockIndent);
            return "|\n" + pad + s.replace("\n", "\n" + pad);
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String pyQuote(String s)
    {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static String sanitizeSlug(String raw)
    {
        if (raw == null || raw.isBlank()) return "uqp_job";
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "uqp_job" : (s.length() > 48 ? s.substring(0, 48) : s);
    }
}
