package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Query;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * Governance approval workflow closing the loop between tenant admins and platform admins.
 * Tenant admins submit quota, temporary extra-concurrency, isolation-upgrade, or resource-scale requests;
 * platform admins approve (atomically applying Console-owned DB mutations via the existing handlers in the
 * same transaction while preserving Console's zero-K8s-RBAC boundary) or reject them.
 */
public final class ApprovalHandler
{
    static final String TARGET = "approval-request";
    private static final Set<String> VALID_STATUSES = Set.of("PENDING", "DELIVERY_PENDING", "APPROVED", "REJECTED", "CANCELED", "ACTIONABLE");

    private record ApplyOutcome(String note, boolean deliveryPending) {}

    private record SubmitInput(
            @NotBlank(message = "租户不能为空")
            @Size(max = 32, message = "租户最多 32 个字符")
            String tenant,
            @NotBlank(message = "申请类型不能为空")
            @OneOf(value = {"TENANT_QUOTA", "TENANT_EXTRA_CONCURRENCY", "RESOURCE_ISOLATION", "RESOURCE_SCALE"},
                    message = "申请类型只能是 TENANT_QUOTA、TENANT_EXTRA_CONCURRENCY、RESOURCE_ISOLATION 或 RESOURCE_SCALE")
            String kind,
            @NotNull(message = "申请参数不能为空")
            JsonNode payload,
            @NotBlank(message = "申请原因不能为空")
            @Size(max = 255, message = "申请原因最多 255 个字符")
            String reason)
    {
        SubmitInput
        {
            tenant = tenant == null ? null : tenant.trim();
            kind = kind == null ? null : kind.trim().toUpperCase(Locale.ROOT);
            reason = reason == null ? null : reason.trim();
        }
    }

    private record ReviewInput(
            @Size(max = 255, message = "审批意见最多 255 个字符")
            String note) {}

    private record DeliverInput(
            @Size(max = 128, message = "交付单号或 PR 引用最多 128 个字符")
            String deliveryRef,
            @Size(max = 255, message = "交付说明最多 255 个字符")
            String note,
            @Size(max = 255, message = "独占入口地址最多 255 个字符")
            String endpointUrl,
            @Size(max = 64, message = "工作负载名最多 64 个字符")
            String gatewayName) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final TenantHandler tenantHandler;
    private final ResourceGroupHandler resourceGroupHandler;
    private final QuotaOverrideHandler quotaOverrideHandler;
    private final ProtectionHandler protectionHandler;

    public ApprovalHandler(
            Jdbi jdbi,
            AuditLog audit,
            TenantHandler tenantHandler,
            ResourceGroupHandler resourceGroupHandler,
            QuotaOverrideHandler quotaOverrideHandler,
            ProtectionHandler protectionHandler)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.tenantHandler = tenantHandler;
        this.resourceGroupHandler = resourceGroupHandler;
        this.quotaOverrideHandler = quotaOverrideHandler;
        this.protectionHandler = protectionHandler;
    }

    public void register(Router router)
    {
        router.get("/api/v1/approvals", ADMIN, this::list)
                .post("/api/v1/approvals", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> submit(h, req.user(), body));
                })
                .post("/api/v1/approvals/{id}/approve", PLATFORM_ADMIN, req -> {
                    long id = parseId(req.path("id"));
                    JsonNode body = req.body().isBlank() ? Json.MAPPER.createObjectNode() : req.json();
                    return jdbi.inTransaction(h -> approve(h, req.user(), id, body));
                })
                .post("/api/v1/approvals/{id}/reject", PLATFORM_ADMIN, req -> {
                    long id = parseId(req.path("id"));
                    JsonNode body = req.body().isBlank() ? Json.MAPPER.createObjectNode() : req.json();
                    return jdbi.inTransaction(h -> reject(h, req.user(), id, body));
                })
                .post("/api/v1/approvals/{id}/deliver", PLATFORM_ADMIN, req -> {
                    long id = parseId(req.path("id"));
                    JsonNode body = req.body().isBlank() ? Json.MAPPER.createObjectNode() : req.json();
                    return jdbi.inTransaction(h -> deliver(h, req.user(), id, body));
                })
                .post("/api/v1/approvals/{id}/cancel", ADMIN, req -> {
                    long id = parseId(req.path("id"));
                    return jdbi.inTransaction(h -> cancel(h, req.user(), id));
                });
    }

    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String tenant = user.listFilter(req.query("tenant"));
        String statusParam = req.query("status");
        String status = null;
        if (statusParam != null && !statusParam.isBlank()) {
            status = statusParam.trim().toUpperCase(Locale.ROOT);
            if (!VALID_STATUSES.contains(status)) {
                throw ApiException.invalid("status", "状态只能是 PENDING、DELIVERY_PENDING、ACTIONABLE、APPROVED、REJECTED 或 CANCELED");
            }
        }
        final String statusFilter = status;
        int limit = UsageHandler.limit(req, 100, 500);
        return jdbi.withHandle(h -> {
            StringBuilder sql = new StringBuilder("SELECT * FROM uqp_approval_request WHERE 1 = 1");
            if ("ACTIONABLE".equals(statusFilter)) {
                sql.append(" AND status IN ('PENDING', 'DELIVERY_PENDING')");
            }
            else if (statusFilter != null) {
                sql.append(" AND status = :status");
            }
            if (tenant != null) {
                sql.append(" AND tenant = :tenant");
            }
            else if (!user.platformAdmin()) {
                sql.append(" AND tenant IN (<tenants>)");
            }
            sql.append(" ORDER BY CASE status WHEN 'PENDING' THEN 0 WHEN 'DELIVERY_PENDING' THEN 1 ELSE 2 END, id DESC LIMIT :limit");
            Query q = h.createQuery(sql.toString()).bind("limit", limit);
            if (statusFilter != null && !"ACTIONABLE".equals(statusFilter)) {
                q.bind("status", statusFilter);
            }
            if (tenant != null) {
                q.bind("tenant", tenant);
            }
            else if (!user.platformAdmin()) {
                q.bindList("tenants", List.copyOf(user.tenants()));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            q.mapToMap().forEach(row -> items.add(toJson(row)));
            return Map.of("approvals", items);
        });
    }

    Map<String, Object> submit(Handle h, ConsoleUser user, JsonNode body)
    {
        SubmitInput in = Validation.bind(body, SubmitInput.class);
        user.requireTenant(in.tenant());
        if (!user.platformAdmin() && Tenants.PUBLIC.equals(in.tenant())) {
            throw ApiException.forbidden("NOT_YOUR_TENANT", "不能对公共租户发起审批申请");
        }
        Tenants.requireExists(h, in.tenant(), "tenant");
        if (!in.payload().isObject()) {
            throw ApiException.invalid("payload", "申请参数必须为 JSON 对象");
        }
        ObjectNode normalizedPayload = validatePayload(in.kind(), in.payload());
        if ("RESOURCE_SCALE".equals(in.kind())) {
            String engine = normalizedPayload.path("engine").asText("");
            String targetName = normalizedPayload.path("targetName").asText("");
            Set<String> allowedSparkPools = !user.platformAdmin() && "SPARK".equals(engine)
                    ? Set.copyOf(Tenants.allowed(h, in.tenant(), Tenants.SPARK))
                    : Set.of();
            validateResourceScaleTarget(in.tenant(), engine, targetName, user.platformAdmin(), allowedSparkPools);
        }
        long id = h.createUpdate("""
                        INSERT INTO uqp_approval_request (tenant, kind, requester, payload_json, reason, status, created_at)
                        VALUES (:tenant, :kind, :requester, :payload, :reason, 'PENDING', CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        """)
                .bind("tenant", in.tenant())
                .bind("kind", in.kind())
                .bind("requester", user.account())
                .bind("payload", Json.write(normalizedPayload))
                .bind("reason", in.reason())
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Long.class)
                .one();
        Map<String, Object> created = toJson(loadForUpdate(h, id));
        audit.recordFor(h, in.tenant(), user.account(), "SUBMIT", TARGET, String.valueOf(id), created);
        Map<String, Object> out = new LinkedHashMap<>(created);
        out.put("status", "ok");
        out.put("requestStatus", "PENDING");
        return out;
    }

    Map<String, Object> approve(Handle h, ConsoleUser user, long id, JsonNode body)
    {
        user.requirePlatformAdmin("审批资源与配额申请");
        ReviewInput review = Validation.bind(body, ReviewInput.class);
        Map<String, Object> row = loadForUpdate(h, id);
        requirePending(row);
        String tenant = Rows.text(row.get("tenant"));
        String kind = Rows.text(row.get("kind"));
        String reason = Rows.text(row.get("reason"));
        JsonNode payload = Json.tryParse(String.valueOf(row.get("payload_json")));
        if (payload == null || !payload.isObject()) {
            throw ApiException.conflict("INVALID_PAYLOAD", "申请单参数损坏，无法自动执行");
        }

        ApplyOutcome outcome = applyApprovedRequest(h, user, tenant, kind, payload, reason);
        String targetStatus = outcome.deliveryPending() ? "DELIVERY_PENDING" : "APPROVED";
        String note = review.note() != null && !review.note().isBlank() ? review.note().trim() : outcome.note();

        h.createUpdate("""
                        UPDATE uqp_approval_request
                        SET status = :status, reviewer = :reviewer, review_note = :note,
                            reviewed_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        WHERE id = :id
                        """)
                .bind("status", targetStatus)
                .bind("reviewer", user.account())
                .bind("note", note)
                .bind("id", id)
                .execute();
        Map<String, Object> updated = toJson(loadForUpdate(h, id));
        audit.recordFor(h, tenant, user.account(), "APPROVE", TARGET, String.valueOf(id), updated);
        Map<String, Object> out = new LinkedHashMap<>(updated);
        out.put("status", "ok");
        out.put("requestStatus", targetStatus);
        out.put("executionNote", outcome.note());
        return out;
    }

    Map<String, Object> deliver(Handle h, ConsoleUser user, long id, JsonNode body)
    {
        user.requirePlatformAdmin("确认运维交付完成");
        DeliverInput input = Validation.bind(body, DeliverInput.class);
        Map<String, Object> row = loadForUpdate(h, id);
        String current = Rows.text(row.get("status"));
        if (!"DELIVERY_PENDING".equals(current)) {
            throw ApiException.conflict("NOT_DELIVERY_PENDING", "只有“已批准·待交付”状态的申请可以标记已交付（当前：" + current + "）");
        }
        String tenant = Rows.text(row.get("tenant"));
        String kind = Rows.text(row.get("kind"));
        JsonNode payload = Json.tryParse(Rows.text(row.get("payload_json")));
        String deliveryRef = input.deliveryRef() == null || input.deliveryRef().isBlank() ? null : input.deliveryRef().trim();
        String note = input.note() == null ? "" : input.note().trim();
        Map<String, Object> dedicatedGateway = null;
        if ("RESOURCE_ISOLATION".equals(kind) && payload != null) {
            String dim = payload.path("dimension").asText("");
            String targetMode = payload.path("targetMode").asText("");
            if ("DEDICATED".equalsIgnoreCase(targetMode)
                    && ("gatewayAnalytic".equals(dim) || "gatewayServing".equals(dim))) {
                String mode = "gatewayAnalytic".equals(dim) ? "analytic" : "serving";
                if (input.endpointUrl() == null || input.endpointUrl().isBlank()) {
                    throw ApiException.invalid("endpointUrl", "交付独占网关时必须填写独占入口地址（例如 https://tenant-uqp.internal:8443）");
                }
                dedicatedGateway = tenantHandler.upsertDedicatedGateway(h, user, tenant, mode, input.gatewayName(), input.endpointUrl(), deliveryRef);
            }
        }
        h.createUpdate("""
                        UPDATE uqp_approval_request
                        SET status = 'APPROVED',
                            delivery_ref = COALESCE(:deliveryRef, delivery_ref),
                            delivered_by = :deliveredBy,
                            delivered_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC',
                            review_note = CASE WHEN :note <> '' THEN :note ELSE review_note END
                        WHERE id = :id
                        """)
                .bind("deliveryRef", deliveryRef)
                .bind("deliveredBy", user.account())
                .bind("note", note)
                .bind("id", id)
                .execute();
        Map<String, Object> updated = toJson(loadForUpdate(h, id));
        audit.recordFor(h, tenant, user.account(), "DELIVER", TARGET, String.valueOf(id), updated);
        Map<String, Object> out = new LinkedHashMap<>(updated);
        out.put("status", "ok");
        out.put("requestStatus", "APPROVED");
        if (dedicatedGateway != null) {
            out.put("gateway", dedicatedGateway);
        }
        return out;
    }

    Map<String, Object> reject(Handle h, ConsoleUser user, long id, JsonNode body)
    {
        user.requirePlatformAdmin("驳回资源与配额申请");
        ReviewInput review = Validation.bind(body, ReviewInput.class);
        Map<String, Object> row = loadForUpdate(h, id);
        requirePending(row);
        String tenant = Rows.text(row.get("tenant"));
        String note = review.note() != null && !review.note().isBlank() ? review.note().trim() : "平台管理员已驳回";
        h.createUpdate("""
                        UPDATE uqp_approval_request
                        SET status = 'REJECTED', reviewer = :reviewer, review_note = :note,
                            reviewed_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        WHERE id = :id
                        """)
                .bind("reviewer", user.account())
                .bind("note", note)
                .bind("id", id)
                .execute();
        Map<String, Object> updated = toJson(loadForUpdate(h, id));
        audit.recordFor(h, tenant, user.account(), "REJECT", TARGET, String.valueOf(id), updated);
        Map<String, Object> out = new LinkedHashMap<>(updated);
        out.put("status", "ok");
        out.put("requestStatus", "REJECTED");
        return out;
    }

    Map<String, Object> cancel(Handle h, ConsoleUser user, long id)
    {
        Map<String, Object> row = loadForUpdate(h, id);
        String tenant = Rows.text(row.get("tenant"));
        user.requireTenant(tenant);
        requirePending(row);
        h.createUpdate("""
                        UPDATE uqp_approval_request
                        SET status = 'CANCELED', reviewer = :reviewer, review_note = :note,
                            reviewed_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        WHERE id = :id
                        """)
                .bind("reviewer", user.account())
                .bind("note", "申请人撤回")
                .bind("id", id)
                .execute();
        Map<String, Object> updated = toJson(loadForUpdate(h, id));
        audit.recordFor(h, tenant, user.account(), "CANCEL", TARGET, String.valueOf(id), updated);
        Map<String, Object> out = new LinkedHashMap<>(updated);
        out.put("status", "ok");
        out.put("requestStatus", "CANCELED");
        return out;
    }

    private ApplyOutcome applyApprovedRequest(Handle h, ConsoleUser user, String tenant, String kind, JsonNode payload, String reason)
    {
        switch (kind) {
            case "TENANT_QUOTA" -> {
                ObjectNode tenantPatch = Json.MAPPER.createObjectNode();
                if (payload.hasNonNull("trinoQuota")) {
                    tenantPatch.put("trinoQuota", payload.get("trinoQuota").asInt());
                }
                if (payload.hasNonNull("sparkQuota")) {
                    tenantPatch.put("sparkQuota", payload.get("sparkQuota").asInt());
                }
                if (payload.hasNonNull("vipTier")) {
                    tenantPatch.put("vipTier", payload.get("vipTier").asText());
                }
                if (!tenantPatch.isEmpty()) {
                    tenantHandler.update(h, user, tenant, tenantPatch);
                }
                if (payload.hasNonNull("defaultMaxConcurrency") || payload.hasNonNull("defaultMaxConcurrencyPerAccount")) {
                    Optional<String> defRg = Tenants.defaultGroup(h, tenant);
                    if (defRg.isPresent()) {
                        ObjectNode rgPatch = Json.MAPPER.createObjectNode();
                        rgPatch.put("name", defRg.get());
                        if (payload.hasNonNull("defaultMaxConcurrency")) {
                            rgPatch.put("maxConcurrency", payload.get("defaultMaxConcurrency").asInt());
                        }
                        if (payload.hasNonNull("defaultMaxConcurrencyPerAccount")) {
                            rgPatch.put("maxConcurrencyPerAccount", payload.get("defaultMaxConcurrencyPerAccount").asInt());
                        }
                        resourceGroupHandler.update(h, user, rgPatch);
                    }
                }
                return new ApplyOutcome("已自动更新租户配额与默认资源组上限", false);
            }
            case "TENANT_EXTRA_CONCURRENCY" -> {
                ObjectNode grant = Json.MAPPER.createObjectNode();
                grant.put("tenant", tenant);
                grant.put("engine", payload.path("engine").asText("trino"));
                if (payload.hasNonNull("account") && !payload.path("account").asText().isBlank()) {
                    grant.put("account", payload.path("account").asText().trim());
                }
                grant.put("extraConcurrency", payload.path("extraConcurrency").asInt());
                grant.put("ttlSeconds", payload.path("ttlSeconds").asLong(3600));
                grant.put("reason", reason == null || reason.isBlank() ? "审批通过临时提额" : reason);
                long overrideId = quotaOverrideHandler.create(h, user, grant);
                return new ApplyOutcome("已自动签发租户临时额外并发（提额编号 #" + overrideId + "）", false);
            }
            case "RESOURCE_ISOLATION" -> {
                String dim = payload.path("dimension").asText();
                String targetMode = payload.path("targetMode").asText();
                ObjectNode tenantPatch = Json.MAPPER.createObjectNode();
                ObjectNode iso = tenantPatch.putObject("isolation");
                iso.put(dim, targetMode);
                tenantHandler.update(h, user, tenant, tenantPatch);
                boolean dedicated = "DEDICATED".equalsIgnoreCase(targetMode);
                String note = dedicated
                        ? "已更新隔离策略 " + dim + " → " + targetMode + "。"
                                + ("trino".equals(dim) || "spark".equals(dim)
                                        ? "请联系引擎提供方交付独占资源，在控制台登记并验证接入后确认交付。"
                                        : "请通过 Helm / GitOps 部署 UQP 独占网关或 Proxy，验证入口后确认交付。")
                        : "已更新隔离策略 " + dim + " → " + targetMode;
                return new ApplyOutcome(note, dedicated);
            }
            case "RESOURCE_SCALE" -> {
                String engine = payload.path("engine").asText("").toUpperCase(Locale.ROOT);
                String targetName = payload.path("targetName").asText("");
                if ("SPARK".equals(engine) && payload.hasNonNull("maxConcurrency") && !targetName.isBlank()) {
                    int maxConc = payload.get("maxConcurrency").asInt();
                    if (maxConc <= 0) {
                        throw ApiException.invalid("payload.maxConcurrency", "Spark Engine 总并发上限必须大于 0");
                    }
                    if (Governance.exists(h, "uqp_spark_pool", "name", targetName)) {
                        ObjectNode poolBody = Json.MAPPER.createObjectNode();
                        poolBody.put("name", targetName);
                        poolBody.put("maxConcurrency", maxConc);
                        protectionHandler.saveSparkPool(h, user, poolBody);
                        return new ApplyOutcome("已更新 Spark Engine " + targetName + " 总并发上限为 " + maxConc, false);
                    }
                    return new ApplyOutcome("Spark Engine " + targetName + " 尚未登记。扩容申请已批准，请联系引擎提供方交付资源，在控制台登记并验证接入后确认交付。", true);
                }
                return new ApplyOutcome("DB_ADAPTER".equals(engine)
                        ? "扩容申请已批准。请通过 Helm / GitOps 调整 UQP DB Proxy 容量，验证后确认交付。"
                        : "扩容申请已批准。请联系引擎提供方调整容量，核对控制台资源登记并验证接入后确认交付。", true);
            }
            default -> throw ApiException.invalid("kind", "不支持的申请类型：" + kind);
        }
    }

    static void validateResourceScaleTarget(String tenant, String engine, String targetName, boolean platformAdmin, Set<String> allowedSparkPools)
    {
        if (!platformAdmin && "SPARK".equalsIgnoreCase(engine) && !allowedSparkPools.contains(targetName)) {
            throw ApiException.forbidden("SPARK_POOL_NOT_ALLOWED",
                    "Spark Engine " + targetName + " 不在租户 " + tenant + " 的允许清单里，不能对该 Engine 发起扩容申请");
        }
    }

    static ObjectNode validatePayload(String kind, JsonNode payload)
    {
        ObjectNode clean = Json.MAPPER.createObjectNode();
        switch (kind) {
            case "TENANT_QUOTA" -> {
                boolean any = false;
                if (payload.hasNonNull("trinoQuota")) {
                    int v = requireIntRange(payload.get("trinoQuota"), "payload.trinoQuota", 0, Tenants.MAX_QUOTA);
                    clean.put("trinoQuota", v);
                    any = true;
                }
                if (payload.hasNonNull("sparkQuota")) {
                    int v = requireIntRange(payload.get("sparkQuota"), "payload.sparkQuota", 0, Tenants.MAX_QUOTA);
                    clean.put("sparkQuota", v);
                    any = true;
                }
                if (payload.hasNonNull("defaultMaxConcurrency")) {
                    int v = requireIntRange(payload.get("defaultMaxConcurrency"), "payload.defaultMaxConcurrency", 0, Tenants.MAX_QUOTA);
                    clean.put("defaultMaxConcurrency", v);
                    any = true;
                }
                if (payload.hasNonNull("defaultMaxConcurrencyPerAccount")) {
                    int v = requireIntRange(payload.get("defaultMaxConcurrencyPerAccount"), "payload.defaultMaxConcurrencyPerAccount", 0, Tenants.MAX_QUOTA);
                    clean.put("defaultMaxConcurrencyPerAccount", v);
                    any = true;
                }
                if (payload.hasNonNull("vipTier")) {
                    String tier = payload.get("vipTier").asText("").trim().toUpperCase(Locale.ROOT);
                    if (!Tenants.VIP_TIERS.contains(tier)) {
                        throw ApiException.invalid("payload.vipTier", "VIP 等级只能是 NONE、P0、P1、P2");
                    }
                    clean.put("vipTier", tier);
                    any = true;
                }
                if (!any) {
                    throw ApiException.invalid("payload", "配额申请至少需填写一项调整参数（Trino 配额、Spark 配额或默认资源组并发）");
                }
            }
            case "TENANT_EXTRA_CONCURRENCY" -> {
                String engine = payload.path("engine").asText("").trim().toLowerCase(Locale.ROOT);
                if (!"trino".equals(engine) && !"spark".equals(engine)) {
                    throw ApiException.invalid("payload.engine", "临时额外并发的引擎只能是 trino 或 spark");
                }
                int extra = requireIntRange(payload.get("extraConcurrency"), "payload.extraConcurrency", 1, Tenants.MAX_QUOTA);
                long ttl = payload.hasNonNull("ttlSeconds")
                        ? requireLongRange(payload.get("ttlSeconds"), "payload.ttlSeconds", 60L, 30L * 24 * 3600)
                        : 3600L;
                clean.put("engine", engine);
                clean.put("extraConcurrency", extra);
                clean.put("ttlSeconds", ttl);
                if (payload.hasNonNull("account") && !payload.path("account").asText().isBlank()) {
                    String acc = payload.path("account").asText().trim();
                    if (acc.length() > 128) {
                        throw ApiException.invalid("payload.account", "账号最多 128 个字符");
                    }
                    clean.put("account", acc);
                }
            }
            case "RESOURCE_ISOLATION" -> {
                String dim = payload.path("dimension").asText("").trim();
                if (!Tenants.ISOLATION_DIMENSIONS.contains(dim)) {
                    throw ApiException.invalid("payload.dimension", "隔离维度只能是 " + String.join("、", Tenants.ISOLATION_DIMENSIONS));
                }
                String mode = payload.path("targetMode").asText("").trim().toUpperCase(Locale.ROOT);
                if (!Tenants.ISOLATION_MODES.contains(mode)) {
                    throw ApiException.invalid("payload.targetMode", "目标隔离模式只能是 SHARED、VIP_ELASTIC 或 DEDICATED");
                }
                clean.put("dimension", dim);
                clean.put("targetMode", mode);
                if (payload.hasNonNull("targetPool") && !payload.path("targetPool").asText().isBlank()) {
                    String pool = payload.path("targetPool").asText().trim();
                    if (pool.length() > 64) {
                        throw ApiException.invalid("payload.targetPool", "目标池名最多 64 个字符");
                    }
                    clean.put("targetPool", pool);
                }
            }
            case "RESOURCE_SCALE" -> {
                String engine = payload.path("engine").asText("").trim().toUpperCase(Locale.ROOT);
                if (!Set.of("TRINO", "SPARK", "DB_ADAPTER").contains(engine)) {
                    throw ApiException.invalid("payload.engine", "扩容引擎只能是 TRINO、SPARK 或 DB_ADAPTER");
                }
                String targetName = payload.path("targetName").asText("").trim();
                if (targetName.isEmpty() || targetName.length() > 64) {
                    throw ApiException.invalid("payload.targetName", "请填写目标资源池/Engine 名称（最多 64 字符）");
                }
                String spec = payload.path("desiredSpec").asText("").trim();
                if (spec.isEmpty() || spec.length() > 128) {
                    throw ApiException.invalid("payload.desiredSpec", "请填写期望规格或副本数说明");
                }
                clean.put("engine", engine);
                clean.put("targetName", targetName);
                clean.put("desiredSpec", spec);
                if (payload.hasNonNull("maxConcurrency")) {
                    clean.put("maxConcurrency", requireIntRange(payload.get("maxConcurrency"), "payload.maxConcurrency", 1, Tenants.MAX_QUOTA));
                }
            }
            default -> throw ApiException.invalid("kind", "不支持的申请类型：" + kind);
        }
        return clean;
    }

    private static int requireIntRange(JsonNode node, String field, int min, int max)
    {
        if (node == null || !node.canConvertToInt()) {
            throw ApiException.invalid(field, "必须填写整数");
        }
        int v = node.asInt();
        if (v < min || v > max) {
            throw ApiException.invalid(field, "取值范围必须在 " + min + " 到 " + max + " 之间");
        }
        return v;
    }

    private static long requireLongRange(JsonNode node, String field, long min, long max)
    {
        if (node == null || !node.canConvertToLong()) {
            throw ApiException.invalid(field, "必须填写整数");
        }
        long v = node.asLong();
        if (v < min || v > max) {
            throw ApiException.invalid(field, "取值范围必须在 " + min + " 到 " + max + " 之间");
        }
        return v;
    }

    private static Map<String, Object> loadForUpdate(Handle h, long id)
    {
        return h.createQuery("SELECT * FROM uqp_approval_request WHERE id = :id FOR UPDATE")
                .bind("id", id)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.notFound("审批申请 #" + id + " 不存在"));
    }

    private static void requirePending(Map<String, Object> row)
    {
        String status = Rows.text(row.get("status"));
        if (!"PENDING".equals(status)) {
            throw ApiException.conflict("ALREADY_REVIEWED", "该申请当前状态为 " + status + "，不能重复操作");
        }
    }

    private static long parseId(String raw)
    {
        try {
            return Long.parseLong(raw);
        }
        catch (NumberFormatException e) {
            throw ApiException.notFound("审批申请 " + raw + " 不存在");
        }
    }

    private static Map<String, Object> toJson(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Rows.longOrNull(row.get("id")));
        m.put("tenant", Rows.text(row.get("tenant")));
        m.put("kind", Rows.text(row.get("kind")));
        m.put("requester", Rows.text(row.get("requester")));
        m.put("payload", row.get("payload_json") == null ? Map.of() : Json.tryParse(String.valueOf(row.get("payload_json"))));
        m.put("reason", Rows.text(row.get("reason")));
        m.put("status", Rows.text(row.get("status")));
        m.put("reviewer", Rows.text(row.get("reviewer")));
        m.put("reviewNote", Rows.text(row.get("review_note")));
        m.put("createdAt", Rows.instant(row.get("created_at")));
        m.put("reviewedAt", Rows.instant(row.get("reviewed_at")));
        m.put("deliveryRef", Rows.text(row.get("delivery_ref")));
        m.put("deliveredBy", Rows.text(row.get("delivered_by")));
        m.put("deliveredAt", Rows.instant(row.get("delivered_at")));
        return m;
    }
}
