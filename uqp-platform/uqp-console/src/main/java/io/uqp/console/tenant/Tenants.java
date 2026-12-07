package io.uqp.console.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import org.jdbi.v3.core.Handle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Tenants as the console stores them (LLD 11.1). A tenant has one quota per engine: the most business-table queries it
 * may run at once on Trino and on Spark, wherever they land (0 means none). Its allow-list names the Trino forwarding
 * groups and Spark pools its resource groups may use, with no numbers: a target on one tenant's list is that tenant's
 * alone, on several it is shared. Quotas are never compared with physical capacity; Trino's own backstop resource
 * groups and the Spark pool totals protect the clusters. Every tenant has exactly one default resource group.
 */
public final class Tenants
{
    /** The built-in tenant of everyone no other tenant claims; it cannot be deleted. */
    public static final String PUBLIC = "public";
    public static final String ID_REGEX = "^[a-z][a-z0-9_]{1,31}$";
    /** Tenant ids end up in Redis keys and the audit record. */
    public static final Pattern ID = Pattern.compile(ID_REGEX);
    public static final String TRINO = "TRINO";
    public static final String SPARK = "SPARK";
    public static final Set<String> KINDS = Set.of(TRINO, SPARK);
    public static final int MAX_QUOTA = 100_000;
    public static final Set<String> VIP_TIERS = Set.of("NONE", "P0", "P1", "P2");
    public static final List<String> ISOLATION_DIMENSIONS = List.of(
            "gatewayAnalytic", "gatewayServing", "dbAnalytic", "dbServing", "spark", "trino");
    public static final Set<String> ISOLATION_MODES = Set.of("SHARED", "VIP_ELASTIC", "DEDICATED");

    /**
     * One tenant: the API shape of a tenant and its value in the change log. Members (departments and people) are
     * separate objects; resource groups and service accounts point at the tenant.
     */
    public record Tenant(
            String id,
            String name,
            int trinoQuota,
            int sparkQuota,
            List<String> trinoGroups,
            List<String> sparkPools,
            List<String> admins,
            String vipTier,
            Map<String, String> isolation)
    {
        public Tenant(String id, String name, int trinoQuota, int sparkQuota, List<String> trinoGroups, List<String> sparkPools, List<String> admins)
        {
            this(id, name, trinoQuota, sparkQuota, trinoGroups, sparkPools, admins, "NONE", defaultIsolation());
        }

        public Tenant
        {
            trinoGroups = List.copyOf(trinoGroups);
            sparkPools = List.copyOf(sparkPools);
            admins = List.copyOf(admins);
            String tier = vipTier == null || vipTier.isBlank() ? "NONE" : vipTier.trim().toUpperCase(Locale.ROOT);
            vipTier = VIP_TIERS.contains(tier) ? tier : "NONE";
            isolation = normalizeIsolation(isolation);
        }

        public List<String> allowed(String kind)
        {
            return TRINO.equals(kind) ? trinoGroups : sparkPools;
        }

        public Map<String, Object> json()
        {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("trinoQuota", trinoQuota);
            m.put("sparkQuota", sparkQuota);
            m.put("trinoGroups", trinoGroups);
            m.put("sparkPools", sparkPools);
            m.put("admins", admins);
            m.put("vipTier", vipTier);
            m.put("isolation", isolation);
            return m;
        }
    }

    private Tenants() {}

    public static Map<String, String> defaultIsolation()
    {
        Map<String, String> m = new LinkedHashMap<>();
        for (String dim : ISOLATION_DIMENSIONS) {
            m.put(dim, "SHARED");
        }
        return Collections.unmodifiableMap(m);
    }

    public static Map<String, String> normalizeIsolation(Map<String, String> raw)
    {
        Map<String, String> m = new LinkedHashMap<>();
        for (String dim : ISOLATION_DIMENSIONS) {
            String v = raw == null ? null : raw.get(dim);
            String mode = v == null || v.isBlank() ? "SHARED" : v.trim().toUpperCase(Locale.ROOT);
            m.put(dim, ISOLATION_MODES.contains(mode) ? mode : "SHARED");
        }
        return Collections.unmodifiableMap(m);
    }

    public static Map<String, String> parseIsolation(Object raw)
    {
        if (raw == null) {
            return defaultIsolation();
        }
        JsonNode node = Json.tryParse(raw.toString());
        if (node == null || !node.isObject()) {
            return defaultIsolation();
        }
        Map<String, String> parsed = new LinkedHashMap<>();
        for (String dim : ISOLATION_DIMENSIONS) {
            JsonNode v = node.get(dim);
            if (v != null && v.isTextual()) {
                parsed.put(dim, v.asText());
            }
        }
        return normalizeIsolation(parsed);
    }

    public static String encodeIsolation(Map<String, String> isolation)
    {
        return Json.write(normalizeIsolation(isolation));
    }

    // ---------------------------------------------------------------- reads

    /** Every tenant, the public one first. */
    public static List<Tenant> all(Handle h)
    {
        Map<String, List<String>> trino = new LinkedHashMap<>();
        Map<String, List<String>> spark = new LinkedHashMap<>();
        h.createQuery("SELECT tenant, kind, target FROM uqp_tenant_allow ORDER BY tenant, kind, target").mapToMap().forEach(r -> {
            String kind = text(r.get("kind")).toUpperCase(Locale.ROOT);
            (TRINO.equals(kind) ? trino : spark).computeIfAbsent(text(r.get("tenant")), _ -> new ArrayList<>()).add(text(r.get("target")));
        });
        Map<String, List<String>> admins = new LinkedHashMap<>();
        h.createQuery("SELECT tenant, account FROM uqp_tenant_admin ORDER BY tenant, account").mapToMap()
                .forEach(r -> admins.computeIfAbsent(text(r.get("tenant")), _ -> new ArrayList<>()).add(text(r.get("account"))));
        List<Tenant> out = new ArrayList<>();
        h.createQuery("SELECT id, name, trino_quota, spark_quota, vip_tier, isolation_json FROM uqp_tenant ORDER BY CASE WHEN id = 'public' THEN 0 ELSE 1 END, id")
                .mapToMap()
                .forEach(r -> {
                    String id = text(r.get("id"));
                    out.add(new Tenant(id, text(r.get("name")), Rows.intOr(r.get("trino_quota"), 0), Rows.intOr(r.get("spark_quota"), 0),
                            trino.getOrDefault(id, List.of()), spark.getOrDefault(id, List.of()), admins.getOrDefault(id, List.of()),
                            Rows.text(r.get("vip_tier")), parseIsolation(r.get("isolation_json"))));
                });
        return out;
    }

    public static Optional<Tenant> find(Handle h, String id)
    {
        if (id == null) {
            return Optional.empty();
        }
        return h.createQuery("SELECT id, name, trino_quota, spark_quota, vip_tier, isolation_json FROM uqp_tenant WHERE id = :id")
                .bind("id", id)
                .mapToMap()
                .findOne()
                .map(r -> new Tenant(id, text(r.get("name")), Rows.intOr(r.get("trino_quota"), 0), Rows.intOr(r.get("spark_quota"), 0),
                        allowed(h, id, TRINO), allowed(h, id, SPARK), admins(h, id),
                        Rows.text(r.get("vip_tier")), parseIsolation(r.get("isolation_json"))));
    }

    public static boolean exists(Handle h, String id)
    {
        return isId(id) && h.createQuery("SELECT 1 FROM uqp_tenant WHERE id = :id").bind("id", id).mapTo(Integer.class).findOne().isPresent();
    }

    /** Locks the tenant row for the rest of the transaction, so it cannot be deleted under a write; false when absent. */
    public static boolean lock(Handle h, String id)
    {
        return isId(id) && h.createQuery("SELECT 1 FROM uqp_tenant WHERE id = :id FOR UPDATE").bind("id", id).mapTo(Integer.class).findOne().isPresent();
    }

    /** Every tenant id is lower case ({@link #ID}). */
    private static boolean isId(String id)
    {
        return id != null && ID.matcher(id).matches();
    }

    /** The tenants an account administers, as uqp_tenant_admin lists them now. */
    public static Set<String> administered(Handle h, String account)
    {
        if (account == null || account.isBlank()) {
            return Set.of();
        }
        return h.createQuery("SELECT tenant FROM uqp_tenant_admin WHERE account = :a ORDER BY tenant")
                .bind("a", account)
                .mapTo(String.class)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public static List<String> admins(Handle h, String tenant)
    {
        return h.createQuery("SELECT account FROM uqp_tenant_admin WHERE tenant = :t ORDER BY account").bind("t", tenant).mapTo(String.class).list();
    }

    /** The tenant a resource group belongs to now; empty when the group does not exist. */
    public static Optional<String> tenantOfGroup(Handle h, String group)
    {
        return h.createQuery("SELECT tenant FROM uqp_resource_group WHERE name = :n").bind("n", group).mapTo(String.class).findOne();
    }

    /** The tenant a service account belongs to now; empty when the account is not registered. */
    public static Optional<String> tenantOfServiceAccount(Handle h, String account)
    {
        return h.createQuery("SELECT tenant FROM uqp_service_account WHERE account = :a").bind("a", account).mapTo(String.class).findOne();
    }

    /** A tenant's default resource group (the first by name if, against the rules, several are marked). */
    public static Optional<String> defaultGroup(Handle h, String tenant)
    {
        return h.createQuery("SELECT name FROM uqp_resource_group WHERE tenant = :t AND is_default = 1 ORDER BY name LIMIT 1")
                .bind("t", tenant)
                .mapTo(String.class)
                .findOne();
    }

    /** The Trino forwarding groups (kind TRINO) or Spark pools (kind SPARK) on a tenant's allow-list. */
    public static List<String> allowed(Handle h, String tenant, String kind)
    {
        return h.createQuery("SELECT target FROM uqp_tenant_allow WHERE tenant = :t AND kind = :k ORDER BY target")
                .bind("t", tenant)
                .bind("k", kind)
                .mapTo(String.class)
                .list();
    }

    public static boolean isAllowed(Handle h, String tenant, String kind, String target)
    {
        return h.createQuery("SELECT 1 FROM uqp_tenant_allow WHERE tenant = :t AND kind = :k AND target = :g")
                .bind("t", tenant)
                .bind("k", kind)
                .bind("g", target)
                .mapTo(Integer.class)
                .findOne()
                .isPresent();
    }

    /** The resource groups of a tenant whose queries go to a forwarding group or pool (it stays on the list while used). */
    public static List<String> groupsUsing(Handle h, String tenant, String kind, String target)
    {
        String column = TRINO.equals(kind) ? "trino_group" : "spark_pool";
        return h.createQuery("SELECT name FROM uqp_resource_group WHERE tenant = :t AND " + column + " = :g ORDER BY name")
                .bind("t", tenant)
                .bind("g", target)
                .mapTo(String.class)
                .list();
    }

    /** The tenants whose allow-list names a forwarding group or pool. */
    public static List<String> tenantsAllowing(Handle h, String kind, String target)
    {
        return h.createQuery("SELECT tenant FROM uqp_tenant_allow WHERE kind = :k AND target = :g ORDER BY tenant")
                .bind("k", kind)
                .bind("g", target)
                .mapTo(String.class)
                .list();
    }

    /** The Trino routing groups that have at least one backend (none before the gateway created its table). */
    public static List<String> routingGroups(Handle h)
    {
        if (!Sql.tableExists(h, "gateway_backend")) {
            return List.of();
        }
        return h.createQuery("SELECT DISTINCT routing_group FROM gateway_backend WHERE routing_group IS NOT NULL ORDER BY routing_group")
                .mapTo(String.class)
                .list();
    }

    public static List<String> sparkPools(Handle h)
    {
        return h.createQuery("SELECT name FROM uqp_spark_pool ORDER BY name").mapTo(String.class).list();
    }

    // ---------------------------------------------------------------- checks

    public static void requireExists(Handle h, String tenant, String field)
    {
        if (!exists(h, tenant)) {
            throw ApiException.invalid(field, "租户 " + tenant + " 不存在");
        }
    }

    /**
     * People, departments and service accounts point only to a tenant that has a default resource group: their queries
     * that match no rule of the tenant go there.
     */
    public static void requireDefaultGroup(Handle h, String tenant, String field)
    {
        if (defaultGroup(h, tenant).isEmpty()) {
            throw new ApiException(409, "NO_DEFAULT_GROUP", "租户 " + tenant + " 还没有默认资源组，归到它的人和服务账号的查询会没处去。请先给它建一个默认资源组",
                    field, Map.of());
        }
    }

    /**
     * Save check of a resource group: its Trino forwarding group (required) and its Spark pool (optional) must be on its
     * tenant's allow-list.
     *
     * @param field the resource group's API field ({@code trinoGroup} or {@code sparkPool})
     */
    public static void requireAllowed(Handle h, String tenant, String kind, String target, String field)
    {
        if (target == null || isAllowed(h, tenant, kind, target)) {
            return;
        }
        throw ApiException.invalid(field, label(kind, target) + " 不在租户 " + tenant + " 的允许清单里。请平台管理员先在「租户」页把它加进允许清单，或换一个清单里的");
    }

    /**
     * An allow-list entry must name something that exists: a forwarding group with at least one Trino backend (not
     * checked before the gateway has created its table), or a registered Spark pool.
     */
    public static void requireTarget(Handle h, String kind, String target, String field)
    {
        if (TRINO.equals(kind)) {
            if (Sql.tableExists(h, "gateway_backend") && !routingGroups(h).contains(target)) {
                throw ApiException.invalid(field, "Trino 路由组 " + target + " 里还没有 Trino Engine，请先在「资源池管理」页面添加，或换一个");
            }
            return;
        }
        if (!sparkPools(h).contains(target)) {
            throw ApiException.invalid(field, "Spark Engine " + target + " 不存在，请先在「资源池管理」里添加这个 Engine");
        }
    }

    /** "Trino 路由组 adhoc" / "Spark Engine pool-a". */
    public static String label(String kind, String target)
    {
        return (TRINO.equals(kind) ? "Trino 路由组 " : "Spark Engine ") + target;
    }

    private static String text(Object v)
    {
        return Objects.toString(v, "").trim();
    }
}
