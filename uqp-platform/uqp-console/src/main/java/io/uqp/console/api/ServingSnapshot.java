package io.uqp.console.api;

import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.Json;
import org.jdbi.v3.core.Handle;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The read-only configuration the serving gateway pulls every 30 seconds ({@code GET /internal/v1/serving/snapshot}).
 * It holds only what the website entry needs and nothing secret:
 * <ul>
 *   <li>{@code allowedNetworks}: the serving entry's networks; an empty list admits no standard token;</li>
 *   <li>{@code serviceAccounts}: only ACTIVE accounts with workload SERVING, as {@code {status, workload, tenant}};</li>
 *   <li>{@code revokedJtis}: revoked tokens and every token of an account that is not ACTIVE (or not registered),
 *       leaving out tokens that expired more than a day ago;</li>
 *   <li>{@code servingGrants}: the data sources each of those accounts may query;</li>
 *   <li>{@code guardRules}: per data source (or {@code *}), its SERVING rule else its {@code *} rule, with the adapter
 *       group's per-instance cap folded in where one is set;</li>
 *   <li>{@code datasources}, {@code adapterGroups}, {@code trinoBackends}: where each data source runs;</li>
 *   <li>{@code dedicatedGateways}: per-tenant dedicated serving gateways ({@code {gatewayName, endpointUrl}}).</li>
 * </ul>
 * Rows are read in {@link #load} and assembled in {@link #content}, which has no database access.
 */
final class ServingSnapshot
{
    /** The rows the snapshot is built from. */
    record Facts(
            List<String> servingNetworks,
            List<Map<String, Object>> accounts,
            List<Map<String, Object>> tokens,
            List<Map<String, Object>> adapterGroups,
            Map<String, String> trinoBackends,
            List<Map<String, Object>> datasources,
            List<Map<String, Object>> grants,
            List<Map<String, Object>> guardRules,
            List<Map<String, Object>> adapterCaps,
            List<Map<String, Object>> dedicatedGateways) {}

    private ServingSnapshot() {}

    static Facts load(Handle h)
    {
        // Active Trino engines as managed on the 资源池管理 page (trino-gateway's own table, created by the analytic
        // gateway on its first start; none before that).
        Map<String, String> trinoBackends = new LinkedHashMap<>();
        if (Sql.tableExists(h, "gateway_backend")) {
            h.createQuery("SELECT name, backend_url FROM gateway_backend WHERE active = TRUE ORDER BY name")
                    .mapToMap()
                    .forEach(r -> trinoBackends.put(String.valueOf(r.get("name")), String.valueOf(r.get("backend_url"))));
        }
        List<Map<String, Object>> dedicatedGateways = Sql.tableExists(h, "uqp_tenant_gateway")
                ? h.createQuery("SELECT tenant, gateway_name, endpoint_url FROM uqp_tenant_gateway WHERE mode = 'serving' ORDER BY tenant")
                        .mapToMap().list()
                : List.of();
        return new Facts(
                h.createQuery("SELECT cidr FROM uqp_allowed_network WHERE entry = 'serving' ORDER BY cidr").mapTo(String.class).list(),
                h.createQuery("SELECT account, workload, status, tenant FROM uqp_service_account ORDER BY account").mapToMap().list(),
                // A day of margin past expiry covers any clock difference; older tokens fail the expiry check anyway.
                h.createQuery("""
                                SELECT jti, account, revoked_at IS NOT NULL AS revoked FROM uqp_sa_token
                                WHERE expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '1 day' ORDER BY jti
                                """)
                        .mapToMap().list(),
                h.createQuery("""
                                SELECT name, group_slug, kind, entry, spark_pool, stateful_set, headless_service, port, strategy
                                FROM uqp_adapter_group WHERE entry = 'serving' ORDER BY name
                                """)
                        .mapToMap().list(),
                trinoBackends,
                h.createQuery("SELECT cid, engine, catalogs_json, adapter_group_serving, trino_cluster_serving FROM uqp_datasource WHERE status = 'ACTIVE' ORDER BY cid")
                        .mapToMap().list(),
                h.createQuery("SELECT account, cid FROM uqp_serving_grant ORDER BY account, cid").mapToMap().list(),
                h.createQuery("""
                                SELECT data_source, workload, max_run_time_sec, max_rows, max_bytes, max_concurrency_per_instance
                                FROM uqp_guard_rule WHERE tenant = '*' AND workload IN ('SERVING', '*')
                                ORDER BY data_source, CASE WHEN workload = 'SERVING' THEN 0 ELSE 1 END
                                """)
                        .mapToMap().list(),
                h.createQuery("SELECT adapter_group, data_source, max_concurrency_per_instance FROM uqp_adapter_cap").mapToMap().list(),
                dedicatedGateways);
    }

    /** Everything in the snapshot except its version, in a stable order (the ETag is a hash of it). */
    static Map<String, Object> content(Facts f)
    {
        Set<String> activeAccounts = new HashSet<>();
        Map<String, Object> servingAccounts = new TreeMap<>();
        for (Map<String, Object> a : f.accounts()) {
            String account = Rows.text(a.get("account"));
            if (account == null || !"ACTIVE".equalsIgnoreCase(Objects.toString(a.get("status"), "").trim())) {
                continue;
            }
            activeAccounts.add(account);
            if ("SERVING".equalsIgnoreCase(Objects.toString(a.get("workload"), "").trim())) {
                String tenant = Rows.text(a.get("tenant"));
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("status", "ACTIVE");
                entry.put("workload", "SERVING");
                entry.put("tenant", tenant == null || tenant.isBlank() ? "public" : tenant);
                servingAccounts.put(account, entry);
            }
        }

        Set<String> revoked = new TreeSet<>();
        for (Map<String, Object> t : f.tokens()) {
            String jti = Rows.text(t.get("jti"));
            if (jti != null && (Rows.bool(t.get("revoked")) || !activeAccounts.contains(Rows.text(t.get("account"))))) {
                revoked.add(jti);
            }
        }

        Map<String, Object> adapterGroups = new LinkedHashMap<>();
        for (Map<String, Object> r : f.adapterGroups()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("name", r.get("name"));
            g.put("groupSlug", r.get("group_slug"));
            g.put("kind", r.get("kind"));
            g.put("entry", r.get("entry"));
            g.put("sparkPool", r.get("spark_pool"));
            g.put("statefulSet", r.get("stateful_set"));
            g.put("headlessService", r.get("headless_service"));
            g.put("port", Rows.intOr(r.get("port"), 8080));
            g.put("strategy", r.get("strategy"));
            adapterGroups.put(String.valueOf(r.get("name")), g);
        }

        Map<String, Map<String, Object>> datasources = new LinkedHashMap<>();
        for (Map<String, Object> r : f.datasources()) {
            String group = Rows.text(r.get("adapter_group_serving"));
            String cluster = Rows.text(r.get("trino_cluster_serving"));
            if (group != null || cluster != null) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("engine", r.get("engine"));
                d.put("adapterGroup", group);
                d.put("trinoCluster", cluster);
                if ("TRINO".equalsIgnoreCase(Objects.toString(r.get("engine"), "").trim())) {
                    List<String> catalogs = parseTrinoCatalogs(Rows.text(r.get("catalogs_json")));
                    if (!catalogs.isEmpty()) {
                        d.put("catalogs", catalogs);
                    }
                }
                datasources.put(String.valueOf(r.get("cid")), d);
            }
        }

        Map<String, List<String>> grants = new LinkedHashMap<>();
        for (Map<String, Object> r : f.grants()) {
            String account = String.valueOf(r.get("account"));
            if (servingAccounts.containsKey(account)) {
                grants.computeIfAbsent(account, _ -> new ArrayList<>()).add(String.valueOf(r.get("cid")));
            }
        }

        Map<String, Map<String, Object>> dedicatedGateways = new TreeMap<>();
        if (f.dedicatedGateways() != null) {
            for (Map<String, Object> r : f.dedicatedGateways()) {
                String mode = Rows.text(r.get("mode"));
                if (mode != null && !"serving".equalsIgnoreCase(mode)) {
                    continue;
                }
                String tenant = Rows.text(r.get("tenant"));
                String endpointUrl = Rows.text(r.get("endpoint_url"));
                if (tenant == null || endpointUrl == null) {
                    continue;
                }
                String gwName = Rows.text(r.get("gateway_name"));
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("gatewayName", gwName == null ? "" : gwName);
                entry.put("endpointUrl", endpointUrl);
                dedicatedGateways.put(tenant, entry);
            }
        }

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("allowedNetworks", List.copyOf(f.servingNetworks()));
        content.put("serviceAccounts", servingAccounts);
        content.put("revokedJtis", List.copyOf(revoked));
        content.put("adapterGroups", adapterGroups);
        content.put("trinoBackends", f.trinoBackends());
        content.put("datasources", datasources);
        content.put("servingGrants", grants);
        content.put("guardRules", guardRules(f.guardRules(), f.adapterCaps(), datasources));
        content.put("dedicatedGateways", new LinkedHashMap<>(dedicatedGateways));
        return content;
    }

    /**
     * The serving gateway looks a rule up by data source, then {@code *}. Each key carries the SERVING rule, else the
     * {@code *} (any workload) rule. Where the data source's serving adapter group has a per-instance cap
     * ({@code uqp_adapter_cap} for the cid, else for {@code *}), the cap replaces the rule's, as on the analytic entry;
     * a data source without a rule of its own then gets a copy of the {@code *} rule carrying the cap.
     */
    static Map<String, Object> guardRules(List<Map<String, Object>> rows, List<Map<String, Object>> caps, Map<String, Map<String, Object>> datasources)
    {
        Map<String, Map<String, Object>> rules = new TreeMap<>();
        for (Map<String, Object> r : rows) {
            Object tenant = r.get("tenant");
            if (tenant != null && !"*".equals(String.valueOf(tenant))) {
                continue;
            }
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("maxRunTimeSec", Rows.intOr(r.get("max_run_time_sec"), 60));
            g.put("maxRows", Rows.longOrNull(r.get("max_rows")));
            g.put("maxBytes", Rows.longOrNull(r.get("max_bytes")));
            g.put("maxConcurrencyPerInstance", Rows.intOr(r.get("max_concurrency_per_instance"), 16));
            // Rows come SERVING first, so the first row of a data source wins.
            rules.putIfAbsent(String.valueOf(r.get("data_source")), g);
        }
        Map<String, Integer> capByKey = new HashMap<>();
        for (Map<String, Object> c : caps) {
            Integer cap = Rows.intOrNull(c.get("max_concurrency_per_instance"));
            if (cap != null && cap > 0) {
                capByKey.put(c.get("adapter_group") + ":" + c.get("data_source"), cap);
            }
        }
        datasources.forEach((cid, d) -> {
            Object group = d.get("adapterGroup");
            if (group == null) {
                return;
            }
            Integer cap = capByKey.getOrDefault(group + ":" + cid, capByKey.get(group + ":*"));
            Map<String, Object> base = rules.getOrDefault(cid, rules.get("*"));
            if (cap != null && base != null) {
                Map<String, Object> folded = new LinkedHashMap<>(base);
                folded.put("maxConcurrencyPerInstance", cap);
                rules.put(cid, folded);
            }
        });
        return new LinkedHashMap<>(rules);
    }

    private static List<String> parseTrinoCatalogs(String catalogsJson)
    {
        if (catalogsJson == null || catalogsJson.isBlank()) {
            return List.of();
        }
        com.fasterxml.jackson.databind.JsonNode node = Json.tryParse(catalogsJson);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        Set<String> names = new TreeSet<>();
        for (com.fasterxml.jackson.databind.JsonNode item : node) {
            String name = item.path("name").asText("").trim().toLowerCase(java.util.Locale.ROOT);
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }
}
