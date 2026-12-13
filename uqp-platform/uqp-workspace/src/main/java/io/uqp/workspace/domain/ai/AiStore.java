package io.uqp.workspace.domain.ai;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.ResourceAclService;
import io.uqp.workspace.support.RouteSupport;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated repository for AI Gateway endpoints, usage logs, Playground sessions, and Agents.
 */
public final class AiStore
{
    private final Jdbi jdbi;
    private final ResourceAclService acl;

    public AiStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
        acl = new ResourceAclService(jdbi);
    }

    /* ==================== AI Endpoints & Usage ==================== */

    public List<Map<String, Object>> listEndpoints(AuthenticatedUser user)
    {
        return acl.visible(user, "ai_endpoint", jdbi.withHandle(h -> h.createQuery("""
                        SELECT e.*,
                               (SELECT COALESCE(SUM(u.prompt_tokens + u.completion_tokens), 0)
                                FROM ws_ai_usage_log u WHERE u.endpoint_id = e.id AND u.created_at > NOW() - INTERVAL '7 days') AS tokens_7d,
                               (SELECT COUNT(*) FROM ws_ai_usage_log u WHERE u.endpoint_id = e.id AND u.created_at > NOW() - INTERVAL '7 days') AS calls_7d
                        FROM ws_ai_endpoint e WHERE e.tenant = :t ORDER BY e.updated_at DESC
                        """)
                .bind("t", user.tenant()).mapToMap().map(AiStore::endpointRow).list()));
    }

    Map<String, Object> requireEndpoint(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> row = getEndpointInternal(user.tenant(), id);
        acl.requireAccess(user, "ai_endpoint", id, permission);
        return row;
    }

    private Map<String, Object> getEndpointInternal(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_ai_endpoint WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne()
                .orElseThrow(() -> WorkspaceApiException.notFound("AI 模型端点不存在或不属于当前租户")));
    }

    public Map<String, Object> createEndpoint(String tenant, String owner, JsonNode body, String encryptedApiKey, String apiKeyHint)
    {
        String name = requireName(body.path("name").asText(""), "模型端点名称");
        String baseUrl = body.path("baseUrl").asText("").trim();
        String modelName = body.path("modelName").asText("").trim();
        if (baseUrl.isEmpty() || modelName.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_ENDPOINT", "模型服务地址（baseUrl）与模型名称（modelName）不能为空");
        }
        String id = newId("aiep");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_ai_endpoint (id, tenant, name, provider, task_type, base_url, model_name, api_key_enc, api_key_hint, rate_limit_rpm, enabled, owner, created_at, updated_at)
                        VALUES (:id, :t, :name, :prov, :task, :url, :model, :enc, :hint, :rpm, :en, :owner, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("prov", nonBlank(body.path("provider").asText(""), "OPENAI_COMPATIBLE").toUpperCase())
                .bind("task", nonBlank(body.path("taskType").asText(""), "CHAT").toUpperCase())
                .bind("url", baseUrl).bind("model", modelName)
                .bind("enc", encryptedApiKey).bind("hint", nonNull(apiKeyHint))
                .bind("rpm", clamp(body.path("rateLimitRpm").asInt(60), 1, 10000))
                .bind("en", body.path("enabled").asBoolean(true))
                .bind("owner", owner).bind("now", ts(now)).execute());
        return endpointRow(getEndpointInternal(tenant, id));
    }

    public Map<String, Object> updateEndpoint(AuthenticatedUser user, String id, JsonNode body, String encryptedApiKey, String apiKeyHint)
    {
        requireEndpoint(user, id, body.has("baseUrl") || body.has("apiKey") ? "OWNER" : "EDITOR");
        String tenant = user.tenant();
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_ai_endpoint", id, tenant, "AI 模型端点不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_ai_endpoint SET
                              name = COALESCE(:name, name),
                              provider = COALESCE(:prov, provider),
                              task_type = COALESCE(:task, task_type),
                              base_url = COALESCE(:url, base_url),
                              model_name = COALESCE(:model, model_name),
                              api_key_enc = COALESCE(:enc, api_key_enc),
                              api_key_hint = COALESCE(:hint, api_key_hint),
                              rate_limit_rpm = COALESCE(:rpm, rate_limit_rpm),
                              enabled = COALESCE(:en, enabled),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "模型端点名称") : null)
                    .bind("prov", body.has("provider") ? body.path("provider").asText("").toUpperCase() : null)
                    .bind("task", body.has("taskType") ? body.path("taskType").asText("").toUpperCase() : null)
                    .bind("url", body.has("baseUrl") ? body.path("baseUrl").asText("").trim() : null)
                    .bind("model", body.has("modelName") ? body.path("modelName").asText("").trim() : null)
                    .bind("enc", encryptedApiKey)
                    .bind("hint", encryptedApiKey != null ? nonNull(apiKeyHint) : null)
                    .bind("rpm", body.has("rateLimitRpm") ? clamp(body.path("rateLimitRpm").asInt(60), 1, 10000) : null)
                    .bind("en", body.has("enabled") ? body.path("enabled").asBoolean() : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return endpointRow(getEndpointInternal(tenant, id));
    }

    public void recordProbe(String tenant, String id, String status, long latencyMs)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate(
                        "UPDATE ws_ai_endpoint SET last_probe_status = :st, last_probe_ms = :ms, last_probe_at = :now, updated_at = :now WHERE id = :id AND tenant = :t")
                .bind("st", status).bind("ms", latencyMs).bind("now", ts(now)).bind("id", id).bind("t", tenant).execute());
    }

    public void recordUsage(String tenant, String account, String endpointId, String endpointName, String source,
            int statusCode, int promptTokens, int completionTokens, long latencyMs)
    {
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_ai_usage_log (endpoint_id, endpoint_name, tenant, account, source, status_code, prompt_tokens, completion_tokens, latency_ms, created_at)
                        VALUES (:eid, :ename, :t, :acc, :src, :sc, :pt, :ct, :ms, :now)
                        """)
                .bind("eid", endpointId).bind("ename", nonNull(endpointName)).bind("t", tenant).bind("acc", account)
                .bind("src", source).bind("sc", statusCode).bind("pt", promptTokens).bind("ct", completionTokens)
                .bind("ms", latencyMs).bind("now", ts(Instant.now())).execute());
    }

    public List<Map<String, Object>> listUsage(AuthenticatedUser user, int limit)
    {
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_ai_usage_log WHERE tenant = :t AND (:admin OR account = :a) ORDER BY created_at DESC LIMIT :lim")
                .bind("t", user.tenant()).bind("admin", RouteSupport.isTenantAdmin(user)).bind("a", user.account())
                .bind("lim", clamp(limit, 1, 200)).mapToMap().list().stream().map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", r.get("id"));
                    m.put("endpointId", r.get("endpoint_id"));
                    m.put("endpointName", r.get("endpoint_name"));
                    m.put("account", r.get("account"));
                    m.put("source", r.get("source"));
                    m.put("statusCode", r.get("status_code"));
                    m.put("promptTokens", r.get("prompt_tokens"));
                    m.put("completionTokens", r.get("completion_tokens"));
                    m.put("latencyMs", r.get("latency_ms"));
                    m.put("errorMessage", null);
                    m.put("createdAt", toInstant(r.get("created_at")));
                    return m;
                }).toList());
    }

    public void deleteEndpoint(AuthenticatedUser user, String id)
    {
        requireEndpoint(user, id, "OWNER");
        deleteById(jdbi, "ws_ai_endpoint", user.tenant(), id, "AI 模型端点不存在或不属于当前租户");
    }

    /* ==================== Playground Sessions ==================== */

    public List<Map<String, Object>> listPlaygroundSessions(String tenant, String account)
    {
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_playground_session WHERE tenant = :t AND account = :acc ORDER BY updated_at DESC LIMIT 50")
                .bind("t", tenant).bind("acc", account).mapToMap().list().stream().map(AiStore::playgroundRow).toList());
    }

    public Map<String, Object> savePlaygroundSession(String tenant, String account, JsonNode body)
    {
        String id = nonBlank(body.path("id").asText(""), newId("pgs"));
        String title = nonBlank(body.path("title").asText(""), "新对话会话");
        Instant now = Instant.now();
        return jdbi.withHandle(h -> h.createQuery("""
                        INSERT INTO ws_playground_session (id, tenant, account, title, endpoint_id, system_prompt, temperature, max_tokens, messages_json, created_at, updated_at)
                        VALUES (:id, :t, :acc, :title, :ep, :sys, :temp, :max, :msgs, :now, :now)
                        ON CONFLICT (id) DO UPDATE SET
                          title = EXCLUDED.title, endpoint_id = EXCLUDED.endpoint_id, system_prompt = EXCLUDED.system_prompt,
                          temperature = EXCLUDED.temperature, max_tokens = EXCLUDED.max_tokens, messages_json = EXCLUDED.messages_json, updated_at = EXCLUDED.updated_at
                        WHERE ws_playground_session.tenant = :t AND ws_playground_session.account = :acc
                        RETURNING *
                        """)
                .bind("id", id).bind("t", tenant).bind("acc", account).bind("title", title)
                .bind("ep", blankToNull(body.path("endpointId").asText("")))
                .bind("sys", body.path("systemPrompt").asText(""))
                .bind("temp", body.path("temperature").asDouble(0.2))
                .bind("max", clamp(body.path("maxTokens").asInt(1024), 64, 32768))
                .bind("msgs", toJsonArray(body.get("messages"))).bind("now", ts(now))
                .mapToMap().findOne().map(AiStore::playgroundRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("会话不存在或不属于当前账号")));
    }

    public void deletePlaygroundSession(String tenant, String account, String id)
    {
        jdbi.useHandle(h -> h.createUpdate("DELETE FROM ws_playground_session WHERE id = :id AND tenant = :t AND account = :acc")
                .bind("id", id).bind("t", tenant).bind("acc", account).execute());
    }

    /* ==================== Agents ==================== */

    public List<Map<String, Object>> listAgents(AuthenticatedUser user)
    {
        return acl.visible(user, "agent", jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_agent WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", user.tenant()).mapToMap().map(AiStore::agentRow).list()));
    }

    public Map<String, Object> requireAgent(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> row = getAgent(user.tenant(), id);
        acl.requireAccess(user, "agent", id, permission);
        return row;
    }

    private Map<String, Object> getAgent(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_agent WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(AiStore::agentRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("智能体不存在或不属于当前租户")));
    }

    public Map<String, Object> createAgent(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "智能体名称");
        String id = newId("agt");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_agent (id, tenant, name, description, owner, endpoint_id, system_prompt, tools_json, default_cid, default_engine, default_catalog, status, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :ep, :sys, :tools, :cid, :eng, :cat, 'ACTIVE', :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("ep", blankToNull(body.path("endpointId").asText("")))
                .bind("sys", body.path("systemPrompt").asText("你是 UQP 企业湖仓数据分析智能体，只执行只读 SQL 并给出清晰中文结论。"))
                .bind("tools", body.has("tools") ? toJsonArray(body.get("tools")) : "[\"uqp_sql_query\",\"catalog_probe\"]")
                .bind("cid", body.path("defaultCid").asText(""))
                .bind("eng", nonBlank(body.path("defaultEngine").asText(""), "TRINO").toUpperCase())
                .bind("cat", body.path("defaultCatalog").asText("")).bind("now", ts(now)).execute());
        return getAgent(tenant, id);
    }

    public void touchAgentRun(String tenant, String id)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("UPDATE ws_agent SET run_count = run_count + 1, last_run_at = :now, updated_at = :now WHERE id = :id AND tenant = :t")
                .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute());
    }

    public void deleteAgent(AuthenticatedUser user, String id)
    {
        requireAgent(user, id, "OWNER");
        deleteById(jdbi, "ws_agent", user.tenant(), id, "智能体不存在或不属于当前租户");
    }

    /* ==================== Row Mappers ==================== */

    public static Map<String, Object> endpointRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("provider", r.get("provider"));
        m.put("taskType", r.get("task_type"));
        m.put("baseUrl", r.get("base_url"));
        m.put("modelName", r.get("model_name"));
        m.put("hasApiKey", r.get("api_key_enc") != null && !String.valueOf(r.get("api_key_enc")).isBlank());
        m.put("apiKeyHint", r.get("api_key_hint"));
        m.put("rateLimitRpm", r.get("rate_limit_rpm"));
        m.put("enabled", Boolean.TRUE.equals(r.get("enabled")));
        m.put("owner", r.get("owner"));
        m.put("lastProbeStatus", r.get("last_probe_status"));
        m.put("lastProbeMs", r.get("last_probe_ms"));
        m.put("lastProbeAt", toInstant(r.get("last_probe_at")));
        m.put("tokens7d", num(r.get("tokens_7d")));
        m.put("calls7d", num(r.get("calls_7d")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> playgroundRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("title", r.get("title"));
        m.put("endpointId", r.get("endpoint_id"));
        m.put("systemPrompt", r.get("system_prompt"));
        m.put("temperature", r.get("temperature"));
        m.put("maxTokens", r.get("max_tokens"));
        m.put("messages", parseJsonOr(r.get("messages_json"), List.of()));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> agentRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("endpointId", r.get("endpoint_id"));
        m.put("systemPrompt", r.get("system_prompt"));
        m.put("tools", parseJsonOr(r.get("tools_json"), List.of()));
        m.put("defaultCid", r.get("default_cid"));
        m.put("defaultEngine", r.get("default_engine"));
        m.put("defaultCatalog", r.get("default_catalog"));
        m.put("status", r.get("status"));
        m.put("runCount", r.get("run_count"));
        m.put("lastRunAt", toInstant(r.get("last_run_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
