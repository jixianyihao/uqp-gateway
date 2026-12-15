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
                    if ("UNSUPPORTED_ENGINE".equals(e.code())) {
                        widget.put("lastError", e.getMessage());
                    }
                    else if (e.status() == 403 || e.status() == 404) {
                        widget.put("lastError", "无权访问关联查询或底表，或关联查询已删除");
                    }
                    else {
                        throw e;
                    }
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

    public Map<String, Object> benchmarkGenie(AuthenticatedUser user, String clientIp, String spaceId, JsonNode body)
    {
        if (!isScopedQuestion(body, 3)) {
            throw WorkspaceApiException.badRequest("INVALID_GENIE_BENCHMARK", "评测仅接受问题、可选的分析上下文、预期账号和租户");
        }
        if (!matchesSession(user, body)) {
            throw WorkspaceApiException.forbidden("GENIE_BENCHMARK_IDENTITY_CHANGED", "当前账号或租户已变化，请重新开始评测");
        }
        var ask = WorkspaceJson.MAPPER.createObjectNode().put("question", body.get("question").textValue())
                .put("aggregateOnly", true);
        if (body.has("context")) ask.set("context", body.get("context"));
        return askGenie(user, clientIp, spaceId, ask, true);
    }

    private static boolean isScopedQuestion(JsonNode body, int requiredFields)
    {
        return body != null && body.isObject() && body.path("expectedAccount").isTextual()
                && body.path("expectedTenantId").isTextual() && body.path("question").isTextual()
                && (!body.has("context") || body.get("context").isObject())
                && body.size() == requiredFields + (body.has("context") ? 1 : 0);
    }

    // Expected identity only detects a session switch. It never selects an execution identity.
    private static boolean matchesSession(AuthenticatedUser user, JsonNode body)
    {
        return user.account().equals(body.get("expectedAccount").textValue())
                && user.tenant().equals(body.get("expectedTenantId").textValue());
    }

    private static String genieQuestion(JsonNode body)
    {
        String question = body.path("question").isTextual() ? body.get("question").textValue().strip() : "";
        if (question.isEmpty() || question.length() > 2000) {
            throw WorkspaceApiException.badRequest("INVALID_QUESTION", "请填写 1 到 2000 字的自然语言问题");
        }
        return question;
    }

    public Map<String, Object> saveGenieQuery(AuthenticatedUser user, String clientIp, String spaceId, JsonNode body)
    {
        if (!isScopedQuestion(body, 6) || !body.path("name").isTextual()
                || !body.path("queryFingerprint").isTextual() || !body.path("requestKey").isTextual()) {
            throw WorkspaceApiException.badRequest("INVALID_GENIE_QUERY", "请提供原始问题、可选上下文、账号、租户、查询名称、指纹和请求编号");
        }
        if (!matchesSession(user, body)) {
            throw WorkspaceApiException.forbidden("GENIE_QUERY_IDENTITY_CHANGED", "当前账号或租户已变化，请重新问数后保存");
        }
        String question = genieQuestion(body);
        var save = GenieQuerySave.parse(body, question);
        var plan = save.resolve(user, spaceId, visibleGenieSpace(user, spaceId));
        var draft = plan.draft();
        String token = auth.requireUserSsoToken(user);
        var columns = genieColumns(user, token, clientIp, draft.cid(), draft.engine(), plan.query().source(), true);
        if (!plan.query().supportedBy(columns)) throw GenieQuerySave.changed();
        var reader = new TrinoStatementBridge.ResultReader(user.tenant(), user.account(), token, clientIp,
                user.identity().dedicatedEndpoint());
        bridge.checkTaskAccess(reader, draft.cid(), draft.catalog(), draft.schema(), draft.sql(), true);

        // The space grant or binding may change while metadata or table access is being checked.
        save.resolve(user, spaceId, visibleGenieSpace(user, spaceId));
        var result = workspaceStore.createQuery(user.tenant(), user.account(), null, draft, save.request(clientIp));
        return save.receipt(user, draft, result);
    }

    private Map<String, Object> visibleGenieSpace(AuthenticatedUser user, String spaceId)
    {
        return store.requireVisible(user, "genie", store.getGenieSpace(user.tenant(), spaceId));
    }

    private Map<String, String> genieColumns(AuthenticatedUser user, String token, String clientIp, String cid,
            String engine, GenieQueryPlanner.Source source, boolean bypassCache)
    {
        // Never use the space defaults to describe a fully qualified table from another catalog.
        var metadata = bridge.listColumns(user.tenant(), user.account(), token, clientIp,
                user.identity().dedicatedEndpoint(), cid, engine, source.catalog(), source.schema(), source.table(), bypassCache);
        Map<String, String> columns = new LinkedHashMap<>();
        for (var column : metadata) {
            columns.put(str(column.get("name")).toLowerCase(Locale.ROOT), str(column.get("type")));
        }
        return columns;
    }

    public Map<String, Object> askGenie(AuthenticatedUser user, String clientIp, String spaceId, JsonNode body)
    {
        return askGenie(user, clientIp, spaceId, body, false);
    }

    private Map<String, Object> askGenie(AuthenticatedUser user, String clientIp, String spaceId, JsonNode body, boolean bypassCache)
    {
        String question = genieQuestion(body);
        boolean aggregateOnly = body.has("aggregateOnly");
        if ((aggregateOnly && !body.get("aggregateOnly").isBoolean())
                || body.size() != 1 + (body.has("context") ? 1 : 0) + (aggregateOnly ? 1 : 0)) {
            throw WorkspaceApiException.badRequest("INVALID_GENIE_CONTEXT", "问数只接受问题、结构化分析上下文和聚合限制");
        }
        long started = System.currentTimeMillis();
        Map<String, Object> space = visibleGenieSpace(user, spaceId);
        String cid = str(space.get("cid")).strip();
        String engine = nonBlank(str(space.get("engine")), "TRINO");
        String endpoint = str(space.get("aiEndpointId")).strip();
        // The local question tool may narrow the space's capabilities, never expand them.
        boolean configured = !body.path("aggregateOnly").asBoolean(false)
                && !endpoint.isEmpty() && !"builtin-uqp-sql".equals(endpoint);
        var plan = new GenieQueryPlanner(space).plan(question, body.get("context"), configured);
        var analysis = plan.analysis();
        String mode = plan.usesModel() ? "LLM_GATEWAY" : "SCHEMA_ENGINE";
        if (!plan.clarification().isEmpty()) {
            return genieAnswer(spaceId, user.account(), question, plan.clarification(), "", mode,
                    "NEEDS_CLARIFICATION", null, null, started, analysis);
        }
        if (cid.isEmpty() || (plan.usesModel() && aiGateway == null)) {
            return genieAnswer(spaceId, user.account(), question, "问数数据源或模型服务不可用，未执行查询。", "", mode,
                    "FAILED", null, "GENIE_UNAVAILABLE", started, analysis);
        }

        var source = plan.source();
        String ssoToken = auth.requireUserSsoToken(user);
        var columns = genieColumns(user, ssoToken, clientIp, cid, engine, source, false);
        if (!plan.supportedBy(columns)) {
            return genieAnswer(spaceId, user.account(), question, "当前表缺少指标、日期或分组所需的字段，请核对问数空间绑定的数据表。", "", mode,
                    "FAILED", null, "GENIE_SCHEMA_MISMATCH", started, analysis);
        }

        String sql;
        if (plan.usesModel()) {
            try {
                String prompt = "当前唯一可用的表为 " + source.name() + "，可用字段为 " + WorkspaceJson.write(columns)
                        + "\n业务说明：" + str(space.get("instructions")) + "\n问题：" + question;
                var reply = aiGateway.chatCompletion(user, endpoint, "GENIE",
                        "仅返回一条 Trino 只读 SELECT 聚合查询。使用给定表的完整名称并明确列出字段。"
                                + "不能查询其他表或使用 SELECT *。若问题不明确，不能自行替换为计数或抽样。",
                        List.of(Map.of("role", "user", "content", prompt)), 0.1, 512);
                sql = str(reply.get("content")).strip();
                if (sql.startsWith("```") && sql.endsWith("```") && sql.length() >= 6) {
                    sql = sql.substring(3, sql.length() - 3).replaceFirst("(?i)^sql\\s+", "").strip();
                }
                if (!GenieQueryPlanner.safeModelSql(sql, source)) {
                    return genieAnswer(spaceId, user.account(), question, "模型返回的查询未通过当前问数空间的只读检查，未执行。", "", mode,
                            "FAILED", null, "GENIE_SQL_REJECTED", started, analysis);
                }
            }
            catch (RuntimeException ignored) {
                return genieAnswer(spaceId, user.account(), question, "模型服务未能生成可用查询，请稍后再试。", "", mode,
                        "FAILED", null, "GENIE_MODEL_FAILED", started, analysis);
            }
        }
        else {
            sql = plan.sql();
        }
        // The current viewer's live authorization remains mandatory for every turn, including a repeat or drill-down.
        ExecutionSession exec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "智能问数:" + str(space.get("name")), cid, engine, source.catalog(), source.schema(), sql, true, 100, 30_000L, bypassCache);
        analysis.put("queryId", nonBlank(exec.gatewayQueryId, exec.id));
        if (!"SUCCEEDED".equals(exec.status)) {
            return genieAnswer(spaceId, user.account(), question, "查询未能完成，请核对数据源及访问权限。", sql, mode,
                    "FAILED", null, "GENIE_EXECUTION_FAILED", started, analysis);
        }
        Map<String, Object> compact = Map.of("columns", exec.columns, "rows", new ArrayList<>(exec.previewRows),
                "rowCount", exec.totalRows, "truncated", exec.truncated, "durationMs", System.currentTimeMillis() - started);
        workspaceStore.audit(user.tenant(), user.account(), "GENIE_ASK", "genie", spaceId, clientIp, Map.of("mode", mode));
        var answer = genieAnswer(spaceId, user.account(), question, summarizeResultInChinese(exec), sql, mode,
                "SUCCEEDED", compact, null, started, analysis);
        // Bind the receipt to the exact engine declared by the space.
        if (plan.controlledAggregate() && "TRINO".equals(exec.engine) && exec.engine.equals(engine)) {
            answer.put("queryFingerprint", GenieQuerySave.fingerprint(user, spaceId, cid, engine, source, sql));
        }
        return answer;
    }

    // Questions, generated SQL and answers never become part of the shared space.
    private static Map<String, Object> genieAnswer(String spaceId, String account, String question,
            String answer, String sql, String mode, String status, Object result, String error, long started, Map<String, Object> analysis)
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
        message.put("durationMs", System.currentTimeMillis() - started);
        message.put("analysis", analysis);
        message.put("createdAt", Instant.now());
        return message;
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
