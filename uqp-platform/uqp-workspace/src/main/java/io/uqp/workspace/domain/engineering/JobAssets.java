package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Validates and canonicalizes Airflow 3.4.1 Asset triggers (table-update inputs) and outlets (table outputs)
 * stored in {@code ws_job.trigger_config_json}.
 *
 * <p>All Airflow 3 Asset URIs are strictly tenant-scoped ({@code uqp://<tenant>/table/<fqn>}) so tenants sharing
 * an enterprise Airflow 3 cluster can never trigger or subscribe to another tenant's table assets.
 */
public final class JobAssets
{
    public static final int MAX_ASSETS = 16;
    public static final String TYPE_MANUAL = "MANUAL";
    public static final String TYPE_CRON = "CRON";
    public static final String TYPE_TABLE_UPDATE = "TABLE_UPDATE";
    public static final String TYPE_CRON_OR_TABLE_UPDATE = "CRON_OR_TABLE_UPDATE";

    public static final String LOGIC_ALL = "ALL";
    public static final String LOGIC_ANY = "ANY";

    private static final Set<String> VALID_TYPES = Set.of(
            TYPE_MANUAL, TYPE_CRON, TYPE_TABLE_UPDATE, TYPE_CRON_OR_TABLE_UPDATE);
    private static final Pattern TABLE_FQN = Pattern.compile("[a-z0-9_]{1,64}(?:\\.[a-z0-9_]{1,64}){1,2}");
    private static final Pattern TENANT_ID = Pattern.compile("[a-z0-9_-]{1,32}");

    public record Spec(String type, List<String> inputs, String logic, List<String> outputs)
    {
        public static final Spec EMPTY = new Spec("", List.of(), LOGIC_ALL, List.of());

        public boolean hasAssets()
        {
            return !inputs.isEmpty() || !outputs.isEmpty();
        }

        public boolean hasAssetTrigger()
        {
            return !inputs.isEmpty();
        }

        public List<String> inputUris(String tenant)
        {
            return inputs.stream().map(fqn -> tableUri(tenant, fqn)).toList();
        }

        public List<String> outputUris(String tenant)
        {
            return outputs.stream().map(fqn -> tableUri(tenant, fqn)).toList();
        }

        /** Canonical map stored in trigger_config_json and approval snapshots (empty map when unused). */
        public Map<String, Object> toMap()
        {
            if (!hasAssets() && type.isEmpty()) {
                return Map.of();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            if (!type.isEmpty()) {
                out.put("type", type);
            }
            if (!inputs.isEmpty()) {
                out.put("assetInputs", inputs);
                out.put("assetLogic", logic);
            }
            if (!outputs.isEmpty()) {
                out.put("assetOutputs", outputs);
            }
            return Collections.unmodifiableMap(out);
        }
    }

    private JobAssets() {}

    /** Builds a strictly tenant-isolated Airflow 3 Asset URI for a lakehouse table. */
    public static String tableUri(String tenant, String rawFqn)
    {
        String cleanTenant = tenant == null ? "" : tenant.trim().toLowerCase(Locale.ROOT);
        if (!TENANT_ID.matcher(cleanTenant).matches()) {
            throw invalid("无效的租户标识，无法生成 Airflow 3 Asset URI");
        }
        return "uqp://" + cleanTenant + "/table/" + normalizeFqn(rawFqn);
    }

    /** Parses and validates triggerConfig JSON from an API request, DB row, or approval snapshot. */
    public static Spec parse(JsonNode node)
    {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Spec.EMPTY;
        }
        if (!node.isObject()) {
            throw invalid("triggerConfig 必须是 JSON 对象");
        }
        if (node.isEmpty()) {
            return Spec.EMPTY;
        }
        String rawType = node.path("type").asText("").trim().toUpperCase(Locale.ROOT);
        if (!rawType.isEmpty() && !VALID_TYPES.contains(rawType)) {
            throw invalid("触发类型仅支持 MANUAL / CRON / TABLE_UPDATE / CRON_OR_TABLE_UPDATE");
        }
        List<String> inputs = normalizeList(node.get("assetInputs"), "订阅上游表（assetInputs）");
        List<String> outputs = normalizeList(node.get("assetOutputs"), "产出表（assetOutputs）");

        String rawLogic = node.path("assetLogic").asText(LOGIC_ALL).trim().toUpperCase(Locale.ROOT);
        if (!LOGIC_ALL.equals(rawLogic) && !LOGIC_ANY.equals(rawLogic)) {
            throw invalid("上游表触发逻辑仅支持 ALL（全部就绪）或 ANY（任一更新）");
        }
        if ((TYPE_TABLE_UPDATE.equals(rawType) || TYPE_CRON_OR_TABLE_UPDATE.equals(rawType)) && inputs.isEmpty()) {
            throw invalid("启用上游表更新触发时，请至少声明一张上游数据表");
        }
        for (String out : outputs) {
            if (inputs.contains(out)) {
                throw invalid("作业不能同时订阅并产出同一张表（存在自环触发风险）：" + out);
            }
        }
        String effectiveType = rawType;
        if (effectiveType.isEmpty() && !inputs.isEmpty()) {
            effectiveType = TYPE_TABLE_UPDATE;
        }
        return new Spec(effectiveType, inputs, rawLogic, outputs);
    }

    /** Parses triggerConfig from a Java Map or JsonNode (e.g., jobRow / EtlRelease payload). */
    public static Spec fromObject(Object raw)
    {
        if (raw == null) {
            return Spec.EMPTY;
        }
        if (raw instanceof JsonNode node) {
            return parse(node);
        }
        if (raw instanceof Map<?, ?> map) {
            return map.isEmpty() ? Spec.EMPTY : parse(WorkspaceJson.MAPPER.valueToTree(map));
        }
        throw invalid("triggerConfig 格式无效");
    }

    /** Validates consistency between triggerConfig and scheduleCron. */
    public static void validateWithSchedule(Spec spec, String scheduleCron)
    {
        if (spec == null) {
            return;
        }
        String cron = scheduleCron == null ? "" : scheduleCron.trim();
        if (TYPE_CRON_OR_TABLE_UPDATE.equals(spec.type()) && cron.isEmpty()) {
            throw invalid("「定时 + 表更新混合触发」模式必须同时配置兜底 Cron 表达式");
        }
        if (TYPE_TABLE_UPDATE.equals(spec.type()) && !cron.isEmpty()) {
            throw invalid("纯「上游表更新触发」模式不能同时配置 Cron，如需兜底定时请选择「定时 + 表更新混合触发」");
        }
    }

    /** Normalizes a table FQN into canonical lowercase {@code [catalog.]schema.table}. */
    public static String normalizeFqn(String raw)
    {
        if (raw == null) {
            throw invalid("表资产标识不能为空");
        }
        String clean = raw.trim().replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT);
        if (!TABLE_FQN.matcher(clean).matches()) {
            throw invalid("表资产格式无效（须为 schema.table 或 catalog.schema.table，仅含字母、数字与下划线）：" + raw);
        }
        return clean;
    }

    private static List<String> normalizeList(JsonNode node, String label)
    {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw invalid(label + " 必须是字符串数组");
        }
        if (node.size() > MAX_ASSETS) {
            throw invalid(label + " 最多支持 " + MAX_ASSETS + " 张表");
        }
        Set<String> sorted = new TreeSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw invalid(label + " 元素必须是表名字符串");
            }
            sorted.add(normalizeFqn(item.textValue()));
        }
        return List.copyOf(sorted);
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_JOB_ASSETS", message);
    }
}
