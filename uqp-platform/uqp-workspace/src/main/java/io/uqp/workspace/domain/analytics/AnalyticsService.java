package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.ai.AiGatewayService;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.SqlSafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.isTenantAdmin;
import static io.uqp.workspace.support.StoreSupport.newId;
import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/**
 * Execution service for Analytics: Notebook cell runs, BI Dashboard refresh, SQL Alert evaluation, and Genie NL2SQL.
 */
public final class AnalyticsService
{
    private static final Logger log = LoggerFactory.getLogger(AnalyticsService.class);

    private final AnalyticsStore store;
    private final WorkspaceStore workspaceStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final AiGatewayService aiGateway;
    private final HttpClient outboundHttp;

    public AnalyticsService(
            AnalyticsStore store,
            WorkspaceStore workspaceStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            AiGatewayService aiGateway,
            HttpClient outboundHttp)
    {
        this.store = store;
        this.workspaceStore = workspaceStore;
        this.auth = auth;
        this.bridge = bridge;
        this.aiGateway = aiGateway;
        this.outboundHttp = outboundHttp;
    }

    public static boolean evaluateThreshold(String operator, double observed, double threshold)
    {
        String op = operator == null ? "GT" : operator.trim().toUpperCase(Locale.ROOT);
        return switch (op) {
            case "GT", "ROW_COUNT_GT" -> observed > threshold;
            case "GTE" -> observed >= threshold;
            case "LT" -> observed < threshold;
            case "LTE" -> observed <= threshold;
            case "EQ" -> Math.abs(observed - threshold) < 1e-9;
            case "NEQ" -> Math.abs(observed - threshold) >= 1e-9;
            default -> observed > threshold;
        };
    }

    /* ==================== Notebook Cell Run ==================== */

    public Map<String, Object> runNotebookCell(AuthenticatedUser user, String clientIp, String notebookId, String cellId, JsonNode overrideBody)
    {
        Map<String, Object> nb = store.requireVisible(user, "notebook", store.getNotebook(user.tenant(), notebookId));
        boolean canEdit = Boolean.TRUE.equals(nb.get("canEdit"));
        if (!canEdit && !overrideBody.isEmpty()) {
            throw WorkspaceApiException.forbidden("RESOURCE_FORBIDDEN", "查看者仅可按已保存的定义只读执行单元");
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cells = (List<Map<String, Object>>) nb.get("cells");
        Map<String, Object> target = cells.stream()
                .filter(c -> cellId.equals(c.get("id")))
                .findFirst()
                .orElseThrow(() -> WorkspaceApiException.notFound("笔记本单元不存在"));
        if ("MARKDOWN".equalsIgnoreCase(str(target.get("cellType")))) {
            throw WorkspaceApiException.badRequest("NOT_SQL_CELL", "Markdown 文本单元无需执行 SQL");
        }
        String sql = overrideBody.has("content") ? overrideBody.path("content").asText("") : str(target.get("content"));
        String cid = nonBlank(overrideBody.path("cid").asText(""), nonBlank(str(target.get("cid")), str(nb.get("defaultCid"))));
        String engine = nonBlank(overrideBody.path("engine").asText(""), nonBlank(str(target.get("engine")), str(nb.get("defaultEngine"))));
        String catalog = overrideBody.has("catalog") ? overrideBody.path("catalog").asText("") : nonBlank(str(target.get("catalog")), str(nb.get("defaultCatalog")));
        String schema = overrideBody.has("schema") ? overrideBody.path("schema").asText("") : nonBlank(str(target.get("schema")), str(nb.get("defaultSchema")));
        boolean readOnly = !canEdit || (overrideBody.has("readOnly")
                ? overrideBody.path("readOnly").asBoolean(true)
                : Boolean.TRUE.equals(target.get("readOnly")));

        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                notebookId, str(nb.get("name")) + " / " + nonBlank(str(target.get("title")), cellId),
                cid, engine, catalog, schema, sql, readOnly, 500, 45_000L);

        Map<String, Object> view = exec.toView();
        long dur = view.get("durationMs") instanceof Number n ? n.longValue() : 0L;
        target.put("lastStatus", exec.status);
        target.put("lastDurationMs", dur);
        target.put("lastRowCount", exec.totalRows);
        if ("SUCCEEDED".equals(exec.status)) {
            Map<String, Object> compact = Map.of("columns", exec.columns, "rows", new ArrayList<>(exec.previewRows),
                    "rowCount", exec.totalRows, "truncated", exec.truncated, "durationMs", dur);
            target.put("lastResult", compact);
        }
        else {
            target.put("lastError", exec.error);
        }
        workspaceStore.audit(user.tenant(), user.account(), "NOTEBOOK_RUN_CELL", "notebook", notebookId, clientIp,
                Map.of("cellId", cellId, "status", exec.status));
        return Map.of("notebook", nb, "execution", view);
    }

    /* ==================== Dashboard Refresh ==================== */

    public Map<String, Object> refreshDashboardWidget(AuthenticatedUser user, String clientIp, String dashboardId, String widgetId)
    {
        Map<String, Object> dash = store.requireVisible(user, "dashboard", store.getDashboard(user.tenant(), dashboardId));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> widgets = (List<Map<String, Object>>) dash.get("widgets");
        Map<String, Object> widget = widgets.stream()
                .filter(w -> widgetId.equals(w.get("id")))
                .findFirst()
                .orElseThrow(() -> WorkspaceApiException.notFound("仪表板组件不存在"));
        executeWidget(user, clientIp, widget);
        workspaceStore.audit(user.tenant(), user.account(), "DASHBOARD_REFRESH", "dashboard", dashboardId, clientIp, Map.of("widgetId", widgetId));
        return dash;
    }

    public Map<String, Object> refreshAllDashboardWidgets(AuthenticatedUser user, String clientIp, String dashboardId)
    {
        Map<String, Object> dash = store.requireVisible(user, "dashboard", store.getDashboard(user.tenant(), dashboardId));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> widgets = (List<Map<String, Object>>) dash.get("widgets");
        int refreshed = 0;
        for (Map<String, Object> widget : widgets) {
            if (!"TEXT".equalsIgnoreCase(str(widget.get("widgetType")))) {
                try {
                    executeWidget(user, clientIp, widget);
                }
                catch (WorkspaceApiException e) {
                    // One inaccessible reference must not disclose its SQL or prevent other authorized charts.
                    if (e.status() != 403 && e.status() != 404) {
                        throw e;
                    }
                    widget.put("lastError", "无权访问关联查询或底表，或关联查询已删除");
                }
                refreshed++;
            }
        }
        workspaceStore.audit(user.tenant(), user.account(), "DASHBOARD_REFRESH", "dashboard", dashboardId, clientIp, Map.of("widgetCount", refreshed));
        return dash;
    }

    private Map<String, Object> source(AuthenticatedUser user, Map<String, Object> definition)
    {
        String queryId = str(definition.get("queryId")).trim();
        if (queryId.isEmpty()) {
            return definition;
        }
        // A linked query is resolved as the viewer. Never execute a stale copy or the dashboard's target override.
        return workspaceStore.getQuery(user.tenant(), user.account(), isTenantAdmin(user), queryId);
    }

    private void executeWidget(AuthenticatedUser user, String clientIp, Map<String, Object> widget)
    {
        Map<String, Object> source = source(user, widget);
        String sql = str(source.get("sql")).trim();
        if (sql.isEmpty()) {
            widget.put("lastError", "组件未配置 SQL 语句");
            return;
        }
        String ssoToken = auth.requireUserSsoToken(user);
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                (String) widget.get("queryId"), "仪表板:" + str(widget.get("title")),
                str(source.get("cid")), nonBlank(str(source.get("engine")), "TRINO"),
                str(source.get("catalog")), str(source.get("schema")), sql, true, 500, 30_000L);
        widget.put("lastRefreshedAt", Instant.now());
        if ("SUCCEEDED".equals(exec.status)) {
            Map<String, Object> view = exec.toView();
            Map<String, Object> compact = Map.of("columns", exec.columns, "rows", new ArrayList<>(exec.previewRows),
                    "rowCount", exec.totalRows, "truncated", exec.truncated, "durationMs", view.get("durationMs"));
            widget.put("lastResult", compact);
        }
        else {
            String errMsg = exec.error != null ? exec.error.message() : ("执行失败(" + exec.status + ")");
            widget.put("lastError", errMsg);
        }
    }

    /* ==================== Alert Evaluation ==================== */

    public Map<String, Object> evaluateAlert(AuthenticatedUser user, String clientIp, String alertId)
    {
        Map<String, Object> alert = store.requireVisible(user, "alert", store.getAlert(user.tenant(), alertId));
        Map<String, Object> source = source(user, alert);
        String ssoToken = auth.requireUserSsoToken(user);
        long t0 = System.currentTimeMillis();
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                (String) alert.get("queryId"), "告警检测:" + str(alert.get("name")),
                str(source.get("cid")), nonBlank(str(source.get("engine")), "TRINO"),
                str(source.get("catalog")), str(source.get("schema")),
                str(source.get("sql")), true, 200, 30_000L);
        long dur = System.currentTimeMillis() - t0;

        String op = nonBlank(str(alert.get("operator")), "GT").toUpperCase(Locale.ROOT);
        double threshold = alert.get("threshold") instanceof Number n ? n.doubleValue() : 0.0;
        String thresholdText = op + " " + threshold;

        if (!"SUCCEEDED".equals(exec.status)) {
            String errMsg = exec.error != null ? exec.error.message() : "SQL 执行异常";
            workspaceStore.audit(user.tenant(), user.account(), "ALERT_EVALUATE", "alert", alertId, clientIp, Map.of("state", "ERROR"));
            return store.recordAlertEvaluation(user.tenant(), alert, user.account(), "ERROR", "-", thresholdText, errMsg, null, dur);
        }

        double observed;
        String observedStr;
        if ("ROW_COUNT_GT".equals(op)) {
            observed = exec.totalRows;
            observedStr = String.valueOf(exec.totalRows);
        }
        else {
            if (exec.previewRows.isEmpty()) {
                return store.recordAlertEvaluation(user.tenant(), alert, user.account(), "OK", "0 (无返回行)", thresholdText, "查询返回 0 行，未触发告警", null, dur);
            }
            int colIdx = 0;
            String valueCol = str(alert.get("valueColumn")).trim();
            if (!valueCol.isEmpty()) {
                for (int i = 0; i < exec.columns.size(); i++) {
                    if (valueCol.equalsIgnoreCase(exec.columns.get(i).name())) {
                        colIdx = i;
                        break;
                    }
                }
            }
            List<Object> firstRow = exec.previewRows.getFirst();
            Object cell = colIdx < firstRow.size() ? firstRow.get(colIdx) : null;
            observedStr = cell == null ? "null" : String.valueOf(cell);
            try {
                observed = cell instanceof Number n ? n.doubleValue() : Double.parseDouble(observedStr.trim());
            }
            catch (Exception e) {
                return store.recordAlertEvaluation(user.tenant(), alert, user.account(), "ERROR", observedStr, thresholdText,
                        "指标列值 [" + observedStr + "] 无法解析为数值，请检查 SQL 或指标列配置", null, dur);
            }
        }

        boolean triggered = evaluateThreshold(op, observed, threshold);
        String state = triggered ? "TRIGGERED" : "OK";
        String msg = triggered
                ? String.format("触发告警：观测值 %s 满足条件 (%s)", observedStr, thresholdText)
                : String.format("指标正常：观测值 %s 未达到触发条件 (%s)", observedStr, thresholdText);

        String webhookStatus = null;
        String webhookUrl = str(alert.get("webhookUrl")).trim();
        if (triggered && Boolean.TRUE.equals(alert.get("canEdit")) && !webhookUrl.isEmpty()) {
            webhookStatus = fireWebhook(webhookUrl, Map.of(
                    "event", "UQP_SQL_ALERT", "tenant", user.tenant(), "alertId", alertId,
                    "severity", str(alert.get("severity"))));
        }

        workspaceStore.audit(user.tenant(), user.account(), "ALERT_EVALUATE", "alert", alertId, clientIp,
                Map.of("state", "CHECKED"));
        return store.recordAlertEvaluation(user.tenant(), alert, user.account(), state, observedStr, thresholdText, msg, webhookStatus, dur);
    }

    private String fireWebhook(String webhookUrl, Map<String, Object> payload)
    {
        try {
            URI uri = OutboundUrlGuard.validate(webhookUrl);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(6))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = outboundHttp.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return "HTTP " + resp.statusCode();
        }
        catch (Exception e) {
            return "FAILED";
        }
    }

    /* ==================== Genie Controlled NL2SQL ==================== */

    public Map<String, Object> askGenie(AuthenticatedUser user, String clientIp, String spaceId, String question)
    {
        if (question == null || question.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_QUESTION", "请输入您要查询的自然语言问题");
        }
        Map<String, Object> space = store.requireVisible(user, "genie", store.getGenieSpace(user.tenant(), spaceId));
        String cid = str(space.get("cid")).trim();
        String engine = nonBlank(str(space.get("engine")), "TRINO");
        String catalog = str(space.get("catalog")).trim();
        String schema = str(space.get("schema")).trim();
        String aiEndpointId = str(space.get("aiEndpointId")).trim();
        String instructions = str(space.get("instructions")).trim();
        JsonNode tablesNode = WorkspaceJson.MAPPER.valueToTree(space.get("tables"));
        List<String> tables = new ArrayList<>();
        if (tablesNode != null && tablesNode.isArray()) {
            tablesNode.forEach(t -> {
                String s = t.asText("").trim();
                if (!s.isEmpty()) tables.add(s);
            });
        }

        String ssoToken = auth.requireUserSsoToken(user);
        Map<String, List<Map<String, Object>>> tableCols = new LinkedHashMap<>();
        if (!cid.isEmpty() && !schema.isEmpty()) {
            for (String tbl : tables) {
                try {
                    String shortTbl = tbl.contains(".") ? tbl.substring(tbl.lastIndexOf('.') + 1) : tbl;
                    tableCols.put(tbl, bridge.listColumns(user.tenant(), user.account(), ssoToken, clientIp,
                            user.identity().dedicatedEndpoint(), cid, engine, catalog, schema, shortTbl));
                }
                catch (RuntimeException e) {
                    log.debug("Genie metadata lookup skipped for {}: {}", tbl, e.getMessage());
                }
            }
        }

        long t0 = System.currentTimeMillis();
        String generatedSql = "";
        String mode = "SCHEMA_ENGINE";
        if (!aiEndpointId.isEmpty() && !"builtin-uqp-sql".equals(aiEndpointId)) {
            try {
                String schemaPrompt = buildGenieSchemaPrompt(engine, catalog, schema, tables, tableCols, instructions);
                Map<String, Object> llm = aiGateway.chatCompletion(user, aiEndpointId, "GENIE",
                        "你是企业湖仓只读 SQL 生成专家。只能输出单条只读 SELECT/WITH/SHOW/DESCRIBE SQL，并用 ```sql ... ``` 包裹，严禁输出写操作。",
                        List.of(Map.of("role", "user", "content", schemaPrompt + "\n\n用户问题：" + question)), 0.1, 512);
                String extracted = SqlSafetyGuard.extractSqlFromMarkdown(str(llm.get("content")));
                if (SqlSafetyGuard.isReadOnlySql(extracted)) {
                    generatedSql = extracted;
                    mode = "LLM_GATEWAY";
                }
            }
            catch (RuntimeException e) {
                log.warn("Genie LLM generation fell back to schema engine: {}", e.getMessage());
            }
        }
        if (generatedSql.isEmpty()) {
            generatedSql = buildDeterministicNl2Sql(question, engine, catalog, schema, tables, tableCols);
        }

        if (!SqlSafetyGuard.isReadOnlySql(generatedSql)) {
            long dur = System.currentTimeMillis() - t0;
            return genieAnswer(spaceId, user.account(), question,
                    "安全拦截：生成的语句不符合只读查询规范，已拒绝下发。", generatedSql, mode, "BLOCKED", null, "READ_ONLY_REQUIRED", dur);
        }

        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "智能问数:" + str(space.get("name")),
                cid, engine, catalog, schema, generatedSql, true, 100, 30_000L);
        long dur = System.currentTimeMillis() - t0;

        if ("SUCCEEDED".equals(exec.status)) {
            String summary = summarizeResultInChinese(exec);
            Map<String, Object> compact = Map.of("columns", exec.columns, "rows", new ArrayList<>(exec.previewRows),
                    "rowCount", exec.totalRows, "truncated", exec.truncated, "durationMs", dur);
            workspaceStore.audit(user.tenant(), user.account(), "GENIE_ASK", "genie", spaceId, clientIp,
                    Map.of("mode", mode));
            return genieAnswer(spaceId, user.account(), question,
                    summary, generatedSql, mode, "SUCCEEDED", compact, null, dur);
        }
        String errMsg = exec.error != null ? exec.error.message() : "查询执行失败";
        return genieAnswer(spaceId, user.account(), question,
                "执行未通过网关校验或引擎报错：" + errMsg, generatedSql, mode, "FAILED", null, errMsg, dur);
    }

    // Questions, generated SQL and answers never become part of the shared space.
    private static Map<String, Object> genieAnswer(String spaceId, String account, String question,
            String answer, String sql, String mode, String status, Object result, String error, long durationMs)
    {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", newId("gmsg"));
        message.put("spaceId", spaceId);
        message.put("account", account);
        message.put("question", question);
        message.put("answerText", answer);
        message.put("generatedSql", sql);
        message.put("engineMode", mode);
        message.put("status", status);
        message.put("result", result);
        message.put("errorMessage", error);
        message.put("durationMs", durationMs);
        message.put("createdAt", Instant.now());
        return message;
    }

    private static String buildGenieSchemaPrompt(String engine, String catalog, String schema, List<String> tables,
            Map<String, List<Map<String, Object>>> tableCols, String instructions)
    {
        StringBuilder sb = new StringBuilder();
        sb.append("查询引擎: ").append(engine);
        if (!catalog.isEmpty()) sb.append(", Catalog: ").append(catalog);
        if (!schema.isEmpty()) sb.append(", Schema: ").append(schema);
        sb.append("\n授权数据表:\n");
        for (String t : tables) {
            sb.append("- ").append(t);
            List<Map<String, Object>> cols = tableCols.get(t);
            if (cols != null && !cols.isEmpty()) {
                sb.append(" (");
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(cols.get(i).get("name")).append(" ").append(cols.get(i).get("type"));
                }
                sb.append(")");
            }
            sb.append("\n");
        }
        if (!instructions.isEmpty()) sb.append("业务口径说明:\n").append(instructions).append("\n");
        return sb.toString();
    }

    private static String buildDeterministicNl2Sql(String question, String engine, String catalog, String schema,
            List<String> tables, Map<String, List<Map<String, Object>>> tableCols)
    {
        String q = question.toLowerCase(Locale.ROOT);
        if (tables.isEmpty()) {
            return ("TRINO".equalsIgnoreCase(engine) && !catalog.isEmpty() && !schema.isEmpty())
                    ? "SHOW TABLES FROM " + catalog + "." + schema
                    : "SELECT 1 AS status, '请先为该问数空间绑定至少一张授权表' AS tip";
        }
        String chosen = tables.getFirst();
        for (String t : tables) {
            String shortName = t.contains(".") ? t.substring(t.lastIndexOf('.') + 1) : t;
            if (q.contains(shortName.toLowerCase(Locale.ROOT))) {
                chosen = t;
                break;
            }
        }
        String fqn = chosen.contains(".") ? chosen : SqlSafetyGuard.buildQualifiedTable(engine, catalog, schema, chosen);
        List<Map<String, Object>> cols = tableCols.getOrDefault(chosen, List.of());

        String textCol = null;
        String numCol = null;
        for (Map<String, Object> c : cols) {
            String cname = str(c.get("name"));
            String ctype = str(c.get("type")).toLowerCase(Locale.ROOT);
            if (textCol == null && (ctype.contains("char") || ctype.contains("string") || ctype.contains("text"))) textCol = cname;
            if (numCol == null && (ctype.contains("int") || ctype.contains("double") || ctype.contains("decimal") || ctype.contains("float") || ctype.contains("number") || ctype.contains("bigint"))) {
                if (!cname.toLowerCase(Locale.ROOT).endsWith("key") && !cname.toLowerCase(Locale.ROOT).endsWith("id")) numCol = cname;
            }
        }
        if (q.contains("多少") || q.contains("总数") || q.contains("行数") || q.contains("count")) {
            if ((q.contains("分组") || q.contains("按") || q.contains("分布") || q.contains("各")) && textCol != null) {
                String agg = numCol != null ? ", ROUND(SUM(" + numCol + "), 2) AS total_" + numCol : "";
                return "SELECT " + textCol + ", COUNT(*) AS cnt" + agg + "\nFROM " + fqn + "\nGROUP BY " + textCol + "\nORDER BY cnt DESC\nLIMIT 20";
            }
            return "SELECT COUNT(*) AS total_rows FROM " + fqn;
        }
        if ((q.contains("排行") || q.contains("前") || q.contains("top") || q.contains("最高") || q.contains("最大") || q.contains("汇总")) && textCol != null && numCol != null) {
            return "SELECT " + textCol + ", COUNT(*) AS record_count, ROUND(SUM(" + numCol + "), 2) AS total_" + numCol + "\nFROM " + fqn + "\nGROUP BY " + textCol + "\nORDER BY total_" + numCol + " DESC\nLIMIT 15";
        }
        if (q.contains("结构") || q.contains("字段") || q.contains("列")) {
            return "DESCRIBE " + fqn;
        }
        return "SELECT * FROM " + fqn + " LIMIT 20";
    }

    private static String summarizeResultInChinese(ExecutionSession exec)
    {
        if (exec.totalRows == 0) {
            return "已执行只读 SQL 查询，当前过滤条件下未命中任何数据行（耗时 " + exec.toView().get("durationMs") + " ms）。";
        }
        if (exec.totalRows == 1 && !exec.previewRows.isEmpty() && exec.columns.size() <= 3) {
            StringBuilder sb = new StringBuilder("查询完成，关键指标结果：");
            List<Object> row = exec.previewRows.getFirst();
            for (int i = 0; i < exec.columns.size() && i < row.size(); i++) {
                if (i > 0) sb.append("，");
                sb.append(exec.columns.get(i).name()).append(" = ").append(row.get(i));
            }
            return sb.append("。").toString();
        }
        return String.format("已通过 UQP 查询网关安全执行只读 SQL，共返回 %d 行 × %d 列结果（预览前 %d 行），下方支持表格与可视化图表切换。",
                exec.totalRows, exec.columns.size(), exec.previewRows.size());
    }
}
