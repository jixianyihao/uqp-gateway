package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.TrinoBackstop;
import io.uqp.console.tenant.TrinoBackstop.Numbers;
import io.uqp.console.tenant.TrinoBackstop.Part;
import io.uqp.console.tenant.TrinoBackstopWriter;
import io.uqp.console.validation.HttpUrl;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * Trino 路由组 (platform admins only): the Trino engines behind each routing group, managed through trino-gateway's own
 * backend API on the analytic gateway ({@code /gateway/backend/*}), so the gateway's health checks and routing stay
 * upstream's. Registering a cluster reads its {@code environment} from its {@code GET /v1/info} and writes its own
 * resource groups (LLD 8.3) before the gateway sends it any query: the numbers come from the request, else the tree
 * already in Trino's database for that environment, else the suggestion for the memory the request gives.
 */
public final class TrinoBackendHandler
{
    private static final Logger log = LoggerFactory.getLogger(TrinoBackendHandler.class);

    private record NameInput(
            @NotBlank(message = "名称不能为空")
            @Size(max = 64, message = "名称最多 64 个字符")
            String name) {}

    private record NewBackendInput(
            @NotBlank(message = "名称不能为空")
            @Pattern(regexp = Validation.BACKEND_NAME_REGEX, message = "名称以字母或数字开头，只能用字母、数字、下划线和短横线，最多 64 个字符")
            String name,
            @NotBlank(message = "请填 Trino 路由组：资源组按这个名字把查询发到这个 Trino Engine")
            String routingGroup) {}

    private record BackendInput(
            @NotBlank(message = "Trino 地址不能为空")
            @Size(max = 512, message = "Trino 地址最多 512 个字符")
            @HttpUrl(message = "Trino 地址要写成 http://主机:端口 这样的地址")
            String proxyTo,
            @Size(max = 512, message = "对外地址最多 512 个字符")
            @HttpUrl(message = "对外地址要写成 http://主机:端口 这样的地址")
            String externalUrl,
            @NotBlank(message = "路由组不能为空")
            @Size(max = 64, message = "路由组最多 64 个字符")
            @Pattern(regexp = Validation.ROUTING_GROUP_REGEX, message = "路由组只能用字母、数字、点、下划线和短横线，最多 64 个字符")
            String routingGroup,
            @NotNull(message = "是否启用要填 true 或 false")
            Boolean active) {}

    private final GatewayClient gateway;
    private final Jdbi jdbi;
    private final AuditLog audit;
    private final TrinoBackstopHandler backstop;

    public TrinoBackendHandler(GatewayClient gateway, Jdbi jdbi, AuditLog audit, TrinoBackstopHandler backstop)
    {
        this.gateway = gateway;
        this.jdbi = jdbi;
        this.audit = audit;
        this.backstop = backstop;
    }

    public void register(Router router)
    {
        router.get("/api/v1/trino-backends", PLATFORM_ADMIN, this::list)
                .put("/api/v1/trino-backends", PLATFORM_ADMIN, this::save)
                .post("/api/v1/trino-backends/{name}/activate", PLATFORM_ADMIN, req -> setActive(req, true))
                .post("/api/v1/trino-backends/{name}/deactivate", PLATFORM_ADMIN, req -> setActive(req, false))
                .delete("/api/v1/trino-backends/{name}", PLATFORM_ADMIN, this::delete);
    }

    private Object list(Request req)
    {
        return Map.of("backends", all().stream().map(TrinoBackendHandler::json).toList());
    }

    private Object save(Request req)
            throws IOException
    {
        JsonNode body = req.json();
        String name = Validation.bind(body, NameInput.class).name();
        JsonNode existing = find(name);
        if (existing == null) {
            checkNewBackend(name, body);
        }
        ObjectNode merged = backendPayload(name, existing, body);
        String proxyTo = merged.get("proxyTo").asText();
        if (existing == null) {
            prepareBackstop(req.user(), name, proxyTo, body);
        }
        else if (!proxyTo.equals(existing.path("proxyTo").asText(""))) {
            requireSameCluster(name, proxyTo);
        }
        String path = existing == null ? "/gateway/backend/modify/add" : "/gateway/backend/modify/update";
        String what = existing == null ? "添加 Trino Engine" : "修改 Trino Engine";
        GatewayClient.Result result = call(what, () -> gateway.postJson(path, Json.write(merged)));
        if (!result.ok()) {
            throw GatewayClient.failed(what, result);
        }
        record(req.operator(), existing == null ? "CREATE" : "UPDATE", name,
                AuditLog.change(existing == null ? null : json(existing), json(merged)));
        return Map.of("status", "ok", "name", name);
    }

    /**
     * Before a new cluster gets queries, its own resource groups must exist in Trino's database (with none, Trino
     * refuses every query): read its environment, store its numbers and write its tree. When the write fails, the
     * cluster is not registered and the numbers stay saved, so registering again retries.
     */
    private void prepareBackstop(ConsoleUser user, String name, String proxyTo, JsonNode body)
    {
        TrinoBackstopWriter.Target target = backstop.probe(name, proxyTo);
        String environment = target.environment();
        Map<Part, Numbers> parts;
        if (body.hasNonNull("backstop")) {
            parts = TrinoBackstop.parseParts(body.get("backstop"));
        }
        else {
            Optional<Map<Part, Numbers>> existing = backstop.existing(environment);
            if (existing.isPresent()) {
                parts = existing.get();
            }
            else if (body.hasNonNull("memoryMb")) {
                parts = TrinoBackstop.suggested(TrinoBackstopHandler.memoryMb(body.get("memoryMb").asText()));
            }
            else {
                throw ApiException.invalid("memoryMb", "Trino 资源组库里还没有这个 Trino Engine（environment " + environment
                        + "）的资源组。请填它能给查询用的内存（MB），控制台按它生成整个 Trino Engine 兜底的数值，登记后可在「资源池管理」里改");
            }
        }
        Map<Part, Numbers> numbers = parts;
        jdbi.useTransaction(h -> backstop.store(h, user, name, environment, numbers, target));
        try {
            backstop.write(user, name, proxyTo);
        }
        catch (ApiException e) {
            throw new ApiException(e.status(), e.code(), "还没登记：" + e.getMessage(), e.field(), Map.of());
        }
    }

    /** A new address must still be the same cluster (the same environment), or its tree would belong to another. */
    private void requireSameCluster(String name, String proxyTo)
    {
        Optional<TrinoBackstop.Cluster> stored = jdbi.withHandle(h -> TrinoBackstopWriter.stored(h, name));
        if (stored.isEmpty()) {
            return;
        }
        String expected = stored.get().environment();
        if (expected == null) {
            throw ApiException.conflict("BACKSTOP_INCOMPLETE", "Trino Engine 各层兜底配置的 environment 不一致，请先按当前 Trino Engine 的实际环境修复");
        }
        String environment = backstop.probe(name, proxyTo).environment();
        if (!environment.equals(expected)) {
            throw new ApiException(409, "ENVIRONMENT_CHANGED", "新地址上的 Trino Engine environment 是 " + environment + "，和登记时的 "
                    + expected + " 不一样，是另一个 Trino Engine。请把它当新的 Trino Engine 登记", "proxyTo", Map.of());
        }
    }

    /** Builds the upstream trino-gateway backend payload without leaking console-only fields such as memoryMb or backstop. */
    static ObjectNode backendPayload(String name, JsonNode existing, JsonNode body)
    {
        ObjectNode merged;
        if (existing != null) {
            merged = existing.deepCopy();
            // Upstream answers externalUrl = proxyTo when none is set (ProxyBackendConfiguration#getExternalUrl).
            // Writing that value back would pin the old address once proxyTo changes, so keep it unset.
            if (merged.path("externalUrl").asText("").equals(merged.path("proxyTo").asText(null))) {
                merged.remove("externalUrl");
            }
        }
        else {
            merged = Json.MAPPER.createObjectNode();
            merged.put("active", true);
            merged.putArray("tags");
        }
        BackendInput in = Validation.merge(body, merged, BackendInput.class);
        merged.put("name", name);
        merged.put("proxyTo", in.proxyTo());
        if (in.externalUrl() == null) {
            merged.remove("externalUrl");
        }
        else {
            merged.put("externalUrl", in.externalUrl());
        }
        merged.put("routingGroup", in.routingGroup());
        merged.put("active", in.active());
        return merged;
    }

    /**
     * A new backend's name is a path segment of the gateway's activate/deactivate API, so it needs no encoding; and it
     * needs a forwarding group, since there is no default one.
     */
    static void checkNewBackend(String name, JsonNode body)
    {
        String group = body != null && body.hasNonNull("routingGroup") ? body.get("routingGroup").asText().trim() : null;
        Validation.validate(new NewBackendInput(name, group));
    }

    private Object setActive(Request req, boolean active)
    {
        String name = req.path("name");
        JsonNode existing = require(name);
        String what = active ? "启用 Trino Engine" : "停用 Trino Engine";
        GatewayClient.Result result = call(what, () -> gateway.postText(
                "/gateway/backend/" + (active ? "activate/" : "deactivate/") + GatewayClient.encode(name), ""));
        if (!result.ok()) {
            throw GatewayClient.failed(what, result);
        }
        record(req.operator(), active ? "ACTIVATE" : "DEACTIVATE", name, AuditLog.change(json(existing), null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("name", name);
        out.put("active", active);
        return out;
    }

    private Object delete(Request req)
    {
        String name = req.path("name");
        JsonNode existing = require(name);
        GatewayClient.Result result = call("删除 Trino Engine", () -> gateway.postText("/gateway/backend/modify/delete", name));
        if (!result.ok()) {
            throw GatewayClient.failed("删除 Trino Engine", result);
        }
        record(req.operator(), "DELETE", name, AuditLog.change(json(existing), null));
        // Its stored backstop numbers go too, so the environment can be registered again; Trino's own tree stays.
        try {
            jdbi.useTransaction(h -> {
                if (TrinoBackstopWriter.stored(h, name).isPresent()) {
                    backstop.delete(h, req.user(), name);
                }
            });
        }
        catch (RuntimeException e) {
            log.error("Trino backend {} was deleted but its backstop numbers were not", name, e);
        }
        return Map.of("status", "ok", "name", name);
    }

    private List<JsonNode> all()
    {
        GatewayClient.Result result = call("读取 Trino 路由组", () -> gateway.get("/gateway/backend/all"));
        JsonNode json = result.json();
        if (!result.ok() || json == null || !json.isArray()) {
            throw GatewayClient.failed("读取 Trino 路由组", result);
        }
        List<JsonNode> out = new ArrayList<>();
        json.forEach(out::add);
        return out;
    }

    private JsonNode find(String name)
    {
        return all().stream().filter(b -> name.equals(b.path("name").asText())).findFirst().orElse(null);
    }

    private JsonNode require(String name)
    {
        JsonNode existing = find(name);
        if (existing == null) {
            throw ApiException.notFound("没有名为 " + name + " 的 Trino Engine");
        }
        return existing;
    }

    /** The API shape; externalUrl falls back to proxyTo as upstream does when none is set. */
    static Map<String, Object> json(JsonNode b)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", b.path("name").asText(null));
        m.put("proxyTo", b.path("proxyTo").asText(null));
        m.put("externalUrl", b.hasNonNull("externalUrl") ? b.get("externalUrl").asText() : b.path("proxyTo").asText(null));
        m.put("routingGroup", b.path("routingGroup").asText(null));
        m.put("active", b.path("active").asBoolean(false));
        return m;
    }

    @FunctionalInterface
    private interface GatewayCall
    {
        GatewayClient.Result run()
                throws IOException;
    }

    private static GatewayClient.Result call(String what, GatewayCall call)
    {
        try {
            return call.run();
        }
        catch (IOException e) {
            throw GatewayClient.unreachable(what, e);
        }
    }

    /** The change already happened on the gateway; a failure to record it is logged, not returned. */
    private void record(String operator, String action, String name, Object detail)
    {
        try {
            jdbi.useHandle(h -> audit.record(h, operator, action, "trino-backend", name, detail));
        }
        catch (RuntimeException e) {
            log.error("Could not record {} of Trino backend {} by {}", action, name, operator, e);
        }
    }
}
