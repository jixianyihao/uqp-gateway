package io.uqp.workspace.domain.ai;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.SqlSafetyGuard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;
import static io.uqp.workspace.support.StoreSupport.truncate;

/**
 * Execution service for AI Gateway probing, OpenAI-compatible chat completions, built-in UQP SQL assistant,
 * and tool-augmented Agent sandbox execution.
 */
public final class AiGatewayService
{
    private final AiStore aiStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final HttpClient outboundHttp;
    private final Function<AuthenticatedUser, List<Map<String, Object>>> alertSnapshotSupplier;

    public AiGatewayService(
            AiStore aiStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            HttpClient outboundHttp,
            Function<AuthenticatedUser, List<Map<String, Object>>> alertSnapshotSupplier)
    {
        this.aiStore = aiStore;
        this.auth = auth;
        this.bridge = bridge;
        this.outboundHttp = outboundHttp;
        this.alertSnapshotSupplier = alertSnapshotSupplier;
    }

    public Map<String, Object> probeEndpoint(AuthenticatedUser user, String endpointId)
    {
        Map<String, Object> ep = aiStore.requireEndpoint(user, endpointId, "VIEWER");
        String baseUrl = str(ep.get("base_url")).replaceAll("/+$", "");
        URI uri = OutboundUrlGuard.validate(baseUrl + "/models");
        String apiKey = auth.decryptSecret(str(ep.get("api_key_enc")));
        long t0 = System.currentTimeMillis();
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET();
            if (apiKey != null && !apiKey.isBlank()) {
                req.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<Void> resp = outboundHttp.send(req.build(), HttpResponse.BodyHandlers.discarding());
            long ms = System.currentTimeMillis() - t0;
            String st = (resp.statusCode() >= 200 && resp.statusCode() < 300) ? "HEALTHY" : ("HTTP_" + resp.statusCode());
            aiStore.recordProbe(user.tenant(), endpointId, st, ms);
            return Map.of("status", st, "httpStatus", resp.statusCode(), "latencyMs", ms,
                    "message", "HEALTHY".equals(st) ? "模型端点连通正常" : ("端点返回状态码 HTTP " + resp.statusCode()));
        }
        catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            aiStore.recordProbe(user.tenant(), endpointId, "ERROR", ms);
            return Map.of("status", "ERROR", "httpStatus", 0, "latencyMs", ms, "message", "探测失败：" + e.getMessage());
        }
    }

    public Map<String, Object> chatCompletion(
            AuthenticatedUser user,
            String endpointId,
            String source,
            String systemPrompt,
            List<Map<String, String>> messages,
            double temperature,
            int maxTokens)
    {
        long t0 = System.currentTimeMillis();
        if (endpointId == null || endpointId.isBlank() || "builtin-uqp-sql".equals(endpointId)) {
            String lastUser = "";
            for (int i = messages.size() - 1; i >= 0; i--) {
                if ("user".equalsIgnoreCase(messages.get(i).get("role"))) {
                    lastUser = messages.get(i).getOrDefault("content", "");
                    break;
                }
            }
            String reply = buildBuiltinSqlAssistantReply(lastUser);
            long ms = System.currentTimeMillis() - t0;
            int pt = Math.max(10, lastUser.length() / 2);
            int ct = Math.max(20, reply.length() / 2);
            aiStore.recordUsage(user.tenant(), user.account(), "builtin-uqp-sql", "内置 UQP SQL 智能诊断助手",
                    nonBlank(source, "PLAYGROUND"), 200, pt, ct, ms);
            return Map.of(
                    "endpointId", "builtin-uqp-sql",
                    "model", "uqp-sql-copilot-local",
                    "content", reply,
                    "promptTokens", pt,
                    "completionTokens", ct,
                    "latencyMs", ms);
        }

        Map<String, Object> ep = aiStore.requireEndpoint(user, endpointId, "VIEWER");
        if (!Boolean.TRUE.equals(ep.get("enabled"))) {
            throw WorkspaceApiException.badRequest("ENDPOINT_DISABLED", "该 AI 模型端点已被禁用");
        }
        String baseUrl = str(ep.get("base_url")).replaceAll("/+$", "");
        String targetUrl = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";
        URI uri = OutboundUrlGuard.validate(targetUrl);
        String apiKey = auth.decryptSecret(str(ep.get("api_key_enc")));
        String modelName = str(ep.get("model_name"));
        String epName = str(ep.get("name"));

        List<Map<String, String>> fullMessages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            fullMessages.add(Map.of("role", "system", "content", systemPrompt));
        }
        fullMessages.addAll(messages);

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", modelName);
        reqBody.put("messages", fullMessages);
        reqBody.put("temperature", temperature);
        reqBody.put("max_tokens", Math.max(64, Math.min(maxTokens, 16384)));

        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(reqBody), StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.isBlank()) {
                req.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = outboundHttp.send(req.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 2L * 1024 * 1024));
            long ms = System.currentTimeMillis() - t0;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = "上游模型服务返回 HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 300);
                aiStore.recordUsage(user.tenant(), user.account(), endpointId, epName, nonBlank(source, "PLAYGROUND"),
                        resp.statusCode(), 0, 0, ms);
                throw new WorkspaceApiException(502, "AI_UPSTREAM_ERROR", err);
            }
            JsonNode root = WorkspaceJson.tryParse(resp.body());
            String content = root != null ? root.path("choices").path(0).path("message").path("content").asText("") : resp.body();
            int pt = root != null ? root.path("usage").path("prompt_tokens").asInt(0) : 0;
            int ct = root != null ? root.path("usage").path("completion_tokens").asInt(0) : 0;
            aiStore.recordUsage(user.tenant(), user.account(), endpointId, epName, nonBlank(source, "PLAYGROUND"),
                    resp.statusCode(), pt, ct, ms);
            return Map.of(
                    "endpointId", endpointId,
                    "model", modelName,
                    "content", content,
                    "promptTokens", pt,
                    "completionTokens", ct,
                    "latencyMs", ms);
        }
        catch (WorkspaceApiException e) {
            throw e;
        }
        catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            aiStore.recordUsage(user.tenant(), user.account(), endpointId, epName, nonBlank(source, "PLAYGROUND"),
                    502, 0, 0, ms);
            throw new WorkspaceApiException(502, "AI_GATEWAY_ERROR", "调用模型端点失败：" + e.getMessage());
        }
    }

    public Map<String, Object> runAgent(AuthenticatedUser user, String clientIp, String agentId, String input)
    {
        if (input == null || input.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_INPUT", "请输入智能体执行指令");
        }
        Map<String, Object> agent = aiStore.requireAgent(user, agentId, "VIEWER");
        JsonNode toolsNode = WorkspaceJson.MAPPER.valueToTree(agent.get("tools"));
        Set<String> tools = new LinkedHashSet<>();
        if (toolsNode != null && toolsNode.isArray()) {
            toolsNode.forEach(t -> tools.add(t.asText("")));
        }

        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> trace = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        String ssoToken = auth.requireUserSsoToken(user);

        if (tools.contains("catalog_probe")) {
            try {
                List<Map<String, Object>> catalogs = bridge.listCatalogs(
                        user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint());
                trace.add(Map.of("tool", "catalog_probe", "status", "SUCCEEDED", "summary", "发现 " + catalogs.size() + " 个已授权数据源目录"));
                context.append("当前租户可用数据源目录数: ").append(catalogs.size()).append("\n");
            }
            catch (RuntimeException e) {
                trace.add(Map.of("tool", "catalog_probe", "status", "FAILED", "summary", e.getMessage()));
            }
        }

        if (tools.contains("alert_check") && alertSnapshotSupplier != null) {
            int count = alertSnapshotSupplier.apply(user).size();
            String summary = "当前可查看 " + count + " 条告警规则，触发情况需本人执行检测";
            trace.add(Map.of("tool", "alert_check", "status", "SUCCEEDED", "summary", summary));
            context.append(summary).append('\n');
        }

        if (tools.contains("uqp_sql_query")) {
            String sql = SqlSafetyGuard.extractSqlFromMarkdown(input);
            if (!SqlSafetyGuard.isReadOnlySql(sql)) {
                sql = "SELECT 1 AS heartbeat, current_timestamp AS checked_at";
            }
            String cid = str(agent.get("defaultCid")).trim();
            String engine = nonBlank(str(agent.get("defaultEngine")), "TRINO");
            String catalog = str(agent.get("defaultCatalog")).trim();
            if (!cid.isEmpty()) {
                ExecutionSession exec = bridge.executeSync(
                        user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                        null, "智能体:" + str(agent.get("name")), cid, engine, catalog, "", sql, true, 50, 25_000L);
                trace.add(Map.of("tool", "uqp_sql_query", "status", exec.status,
                        "sql", sql, "rowCount", exec.totalRows,
                        "summary", "SUCCEEDED".equals(exec.status)
                                ? "执行成功，返回 " + exec.totalRows + " 行"
                                : (exec.error != null ? exec.error.message() : "执行失败")));
                context.append("SQL 工具结果: status=").append(exec.status).append(", rows=").append(exec.totalRows).append("\n");
            }
            else {
                trace.add(Map.of("tool", "uqp_sql_query", "status", "SKIPPED", "summary", "该智能体未绑定默认数据源，跳过 SQL 探测"));
            }
        }

        String epId = str(agent.get("endpointId")).trim();
        String answer;
        if (!epId.isEmpty() && !"builtin-uqp-sql".equals(epId)) {
            Map<String, Object> chat = chatCompletion(user, epId, "AGENT",
                    str(agent.get("systemPrompt")),
                    List.of(Map.of("role", "user", "content", "用户任务：" + input + "\n\n工具采集上下文：\n" + context)),
                    0.2, 1024);
            answer = str(chat.get("content"));
        }
        else {
            StringBuilder sb = new StringBuilder();
            sb.append("智能体 **").append(str(agent.get("name"))).append("** 已完成真实工具链执行（租户 `").append(user.tenant()).append("`）：\n\n");
            for (Map<String, Object> step : trace) {
                sb.append("- **").append(step.get("tool")).append("** [").append(step.get("status")).append("]：").append(step.get("summary")).append("\n");
            }
            sb.append("\n如需更丰富的自然语言总结，可在编辑智能体时绑定「AI 网关」中的企业大模型端点。");
            answer = sb.toString();
        }

        aiStore.touchAgentRun(user.tenant(), agentId);
        return Map.of("agentId", agentId, "answer", answer, "toolTrace", trace, "durationMs", System.currentTimeMillis() - t0);
    }

    private static String buildBuiltinSqlAssistantReply(String userPrompt)
    {
        String q = userPrompt == null ? "" : userPrompt.trim();
        String lower = q.toLowerCase(Locale.ROOT);
        if (lower.contains("优化") || lower.contains("性能") || lower.contains("慢")) {
            return """
                    ### UQP 湖仓 SQL 性能优化建议

                    1. **分区裁剪与列裁剪**：避免 `SELECT *`，显式指定所需字段并在 `WHERE` 中优先过滤分区日期列。
                    2. **大表关联优化**：在 Trino / Spark 中将大表放在 `JOIN` 左侧，小维表放在右侧触发 Broadcast Join。
                    3. **聚合与去重**：高基数去重可优先使用 `approx_distinct(col)` 替代 `COUNT(DISTINCT col)`。
                    4. **预览限流**：探索阶段统一增加 `LIMIT 200` 并开启 **只读保护**，减少网关并发占位时间。

                    ```sql
                    -- 示例：Trino 高效聚合模板
                    SELECT mktsegment, COUNT(*) AS customer_cnt, ROUND(SUM(acctbal), 2) AS total_balance
                    FROM tpch.tiny.customer
                    WHERE acctbal > 0
                    GROUP BY mktsegment
                    ORDER BY total_balance DESC
                    LIMIT 20;
                    ```
                    """;
        }
        if (lower.contains("解释") || lower.contains("说明") || lower.contains("explain")) {
            return """
                    ### SQL 逻辑解析与核查要点

                    - **数据源与权限**：UQP 网关会在下发前自动校验目标表的租户归属与表级权限（拒绝无权表时返回 `403 TABLE_DENIED`）。
                    - **执行计划检查**：可在语句前添加 `EXPLAIN` 查看 Trino / Spark 物理计划，重点关注是否存在全表扫描与跨节点 Shuffle。
                    - **提示**：如需接入企业私有大模型（DeepSeek / Qwen / vLLM / OpenAI 兼容服务），请前往 **「AI 网关」** 注册模型端点后即可切换。
                    """;
        }
        if (lower.contains("修复") || lower.contains("报错") || lower.contains("error") || lower.contains("失败")) {
            return """
                    ### 常见 UQP 网关错误排查清单

                    - **403 TABLE_DENIED**：当前账号缺少目标表查询权限，请检查表名归属或联系租户管理员授权。
                    - **429 QUOTA / CONCURRENCY**：租户并发占位或日配额已达上限，请等待在途查询完成或缩小时间范围。
                    - **语法方言差异**：Trino 使用双引号 `"` 引用标识符；MySQL/Doris 使用反引号 `` ` ``。

                    ```sql
                    SELECT current_timestamp AS server_time, 'UQP_OK' AS status;
                    ```
                    """;
        }
        return """
                已收到您的湖仓分析需求：**%s**

                以下为您提供可直接运行的 UQP 标准只读 SQL 参考模板（可在左侧点击「插入编辑器」直接运行）：

                ```sql
                SELECT orderpriority, COUNT(*) AS order_cnt, ROUND(SUM(totalprice), 2) AS total_amount
                FROM tpch.tiny.orders
                GROUP BY orderpriority
                ORDER BY total_amount DESC
                LIMIT 20;
                ```
                """.formatted(q.isEmpty() ? "湖仓 SQL 分析" : truncate(q, 120));
    }
}
