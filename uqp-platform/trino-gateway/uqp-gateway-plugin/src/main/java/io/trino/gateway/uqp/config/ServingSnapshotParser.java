/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.gateway.uqp.auth.CidrMatcher;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingGuardRule;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMeta;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Reads and checks a serving snapshot (console answer, cache file or seed) before it may be used.
 * <p>
 * A snapshot that is not a JSON object, has no version or lacks one of the parts of the contract is refused as a whole,
 * so the previous one stays in use. A single bad entry (a data source whose backend is not listed, a guard rule without
 * a run-time limit) is left out and reported; the rest, revocations included, still applies.
 */
public final class ServingSnapshotParser
{
    /** Every part the console sends; a snapshot missing one is not the console's (or a truncated seed). */
    static final List<String> REQUIRED_PARTS = List.of(
            "version", "allowedNetworks", "serviceAccounts", "revokedJtis", "adapterGroups", "trinoBackends", "datasources", "servingGrants", "guardRules");
    private static final Set<String> ARRAY_PARTS = Set.of("allowedNetworks", "revokedJtis");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // LLD 6.5: a group slug is encoded into adapter query ids, so it is lower-case letters and digits only
    private static final Pattern GROUP_SLUG = Pattern.compile("[a-z0-9]+");

    /** A usable snapshot and the entries left out of it. */
    public record Parsed(ServingSnapshot snapshot, List<String> problems) {}

    public static final class InvalidSnapshotException
            extends Exception
    {
        public InvalidSnapshotException(String message)
        {
            super(message);
        }
    }

    private ServingSnapshotParser() {}

    public static Parsed parse(String json)
            throws InvalidSnapshotException
    {
        JsonNode root;
        try {
            root = json == null ? null : MAPPER.readTree(json);
        }
        catch (IOException e) {
            throw new InvalidSnapshotException("not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidSnapshotException("not a JSON object");
        }
        for (String part : REQUIRED_PARTS) {
            JsonNode node = root.get(part);
            if (node == null || node.isNull()) {
                throw new InvalidSnapshotException("missing " + part);
            }
            boolean expectedShape = "version".equals(part) ? node.isTextual() : (ARRAY_PARTS.contains(part) ? node.isArray() : node.isObject());
            if (!expectedShape) {
                throw new InvalidSnapshotException(part + " has the wrong type");
            }
        }
        String version = root.get("version").asText().trim();
        if (version.isEmpty()) {
            throw new InvalidSnapshotException("blank version");
        }
        JsonNode dedicatedNode = root.get("dedicatedGateways");
        if (dedicatedNode != null && !dedicatedNode.isNull() && !dedicatedNode.isObject()) {
            throw new InvalidSnapshotException("dedicatedGateways has the wrong type");
        }

        List<String> problems = new ArrayList<>();
        Map<String, AdapterGroupMeta> adapterGroups = adapterGroups(root.get("adapterGroups"), problems);
        Map<String, String> trinoBackends = trinoBackends(root.get("trinoBackends"), problems);
        Map<String, TenantGatewayMeta> dedicatedGateways = dedicatedNode != null && dedicatedNode.isObject()
                ? dedicatedGateways(dedicatedNode, problems)
                : Map.of();
        ServingSnapshot snapshot = new ServingSnapshot(
                version,
                allowedNetworks(root.get("allowedNetworks"), problems),
                serviceAccounts(root.get("serviceAccounts"), problems),
                strings(root.get("revokedJtis"), "revokedJtis", problems),
                adapterGroups,
                trinoBackends,
                datasources(root.get("datasources"), adapterGroups, trinoBackends, problems),
                servingGrants(root.get("servingGrants"), problems),
                guardRules(root.get("guardRules"), problems),
                dedicatedGateways);
        return new Parsed(snapshot, List.copyOf(problems));
    }

    private static List<String> allowedNetworks(JsonNode array, List<String> problems)
    {
        List<String> cidrs = new ArrayList<>();
        for (JsonNode item : array) {
            String cidr = item.isTextual() ? item.asText().trim() : "";
            if (CidrMatcher.isValidCidr(cidr)) {
                cidrs.add(cidr);
            }
            else {
                problems.add("allowedNetworks: " + item + " is not a CIDR");
            }
        }
        return cidrs;
    }

    private static Set<String> strings(JsonNode array, String part, List<String> problems)
    {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode item : array) {
            if (item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText().trim());
            }
            else {
                problems.add(part + ": " + item + " is not a name");
            }
        }
        return values;
    }

    private static Map<String, ServingAccount> serviceAccounts(JsonNode object, List<String> problems)
    {
        Map<String, ServingAccount> accounts = new HashMap<>();
        object.properties().forEach(entry -> {
            JsonNode account = entry.getValue();
            if (account.isObject()) {
                String tenant = text(account, "tenant");
                accounts.put(entry.getKey(), new ServingAccount(
                        text(account, "status"),
                        text(account, "workload"),
                        tenant.isEmpty() ? TenantMeta.PUBLIC : tenant));
            }
            else {
                problems.add("serviceAccounts." + entry.getKey() + " is not an object");
            }
        });
        return accounts;
    }

    private static Map<String, TenantGatewayMeta> dedicatedGateways(JsonNode object, List<String> problems)
    {
        Map<String, TenantGatewayMeta> gateways = new HashMap<>();
        object.properties().forEach(entry -> {
            String tenant = entry.getKey() == null ? "" : entry.getKey().trim();
            if (tenant.isEmpty()) {
                problems.add("dedicatedGateways has a blank tenant key");
                return;
            }
            JsonNode node = entry.getValue();
            if (!node.isObject()) {
                problems.add("dedicatedGateways." + tenant + " is not an object");
                return;
            }
            String endpointUrl = text(node, "endpointUrl");
            if (endpointUrl.isEmpty()) {
                problems.add("dedicatedGateways." + tenant + " has no endpointUrl");
                return;
            }
            String gatewayName = text(node, "gatewayName");
            gateways.put(tenant, new TenantGatewayMeta(tenant, "serving", gatewayName, endpointUrl));
        });
        return gateways;
    }

    // Sorted by name, so a duplicated slug keeps the same owner on every pod
    private static Map<String, AdapterGroupMeta> adapterGroups(JsonNode object, List<String> problems)
    {
        Map<String, AdapterGroupMeta> groups = new HashMap<>();
        Map<String, String> ownerBySlug = new HashMap<>();
        new TreeMap<>(fields(object)).forEach((name, group) -> {
            String where = "adapterGroups." + name;
            String slug = text(group, "groupSlug");
            String statefulSet = text(group, "statefulSet");
            String headlessService = text(group, "headlessService");
            JsonNode portNode = group.path("port");
            int port = portNode.isMissingNode() || portNode.isNull() ? 8080 : (portNode.canConvertToInt() && portNode.isIntegralNumber() ? portNode.asInt() : -1);
            SelectionStrategy strategy = strategy(text(group, "strategy"));
            AdapterGroupMeta meta = new AdapterGroupMeta(name, slug, text(group, "kind"), text(group, "entry"),
                    blankToNull(text(group, "sparkPool")), statefulSet, headlessService, port, strategy);
            String problem = !group.isObject() ? "is not an object"
                    : !GROUP_SLUG.matcher(slug).matches() ? "has no valid groupSlug (lower-case letters and digits)"
                    : statefulSet.isEmpty() || headlessService.isEmpty() ? "needs statefulSet and headlessService"
                    : port < 1 || port > 65535 ? "has no valid port"
                    : strategy == null ? "has an unknown strategy " + text(group, "strategy")
                    : !meta.servesEntry("serving") ? "needs entry serving and kind DB or SPARK"
                    : ownerBySlug.containsKey(slug) ? "uses groupSlug " + slug + " of " + ownerBySlug.get(slug)
                    : null;
            if (problem != null) {
                problems.add(where + " " + problem);
                return;
            }
            ownerBySlug.put(slug, name);
            groups.put(name, meta);
        });
        return groups;
    }

    private static SelectionStrategy strategy(String value)
    {
        if (value.isEmpty()) {
            return SelectionStrategy.ROUND_ROBIN;
        }
        try {
            return SelectionStrategy.valueOf(value.toUpperCase(Locale.ENGLISH));
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> trinoBackends(JsonNode object, List<String> problems)
    {
        Map<String, String> backends = new HashMap<>();
        fields(object).forEach((name, value) -> {
            String url = value.isTextual() ? value.asText().trim() : "";
            if (isHttpUrl(url)) {
                backends.put(name, url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
            }
            else {
                problems.add("trinoBackends." + name + " is not an http(s) URL");
            }
        });
        return backends;
    }

    private static boolean isHttpUrl(String url)
    {
        try {
            URI uri = URI.create(url);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) && uri.getHost() != null;
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }

    // A Trino data source runs on a listed Trino cluster, any other on a listed adapter group
    private static Map<String, ServingDataSource> datasources(
            JsonNode object,
            Map<String, AdapterGroupMeta> adapterGroups,
            Map<String, String> trinoBackends,
            List<String> problems)
    {
        Map<String, ServingDataSource> datasources = new HashMap<>();
        fields(object).forEach((cid, ds) -> {
            String where = "datasources." + cid;
            EngineType engine = engine(text(ds, "engine"));
            String adapterGroup = blankToNull(text(ds, "adapterGroup"));
            String trinoCluster = blankToNull(text(ds, "trinoCluster"));
            if (engine == null) {
                problems.add(where + " has an unknown engine " + text(ds, "engine"));
            }
            else if (engine == EngineType.TRINO) {
                if (trinoCluster == null || !trinoBackends.containsKey(trinoCluster)) {
                    problems.add(where + " is a Trino data source whose trinoCluster " + trinoCluster + " is not in trinoBackends");
                }
                else {
                    Set<String> catalogs = new java.util.HashSet<>();
                    JsonNode catNode = ds.get("catalogs");
                    if (catNode != null && catNode.isArray()) {
                        for (JsonNode item : catNode) {
                            String c = item.isTextual() ? item.asText().trim().toLowerCase(Locale.ENGLISH) : "";
                            if (!c.isEmpty()) {
                                catalogs.add(c);
                            }
                        }
                    }
                    datasources.put(cid, new ServingDataSource(engine, null, trinoCluster, catalogs));
                }
            }
            else if (adapterGroup == null || !adapterGroups.containsKey(adapterGroup)) {
                problems.add(where + " runs on adapterGroup " + adapterGroup + ", which is not in adapterGroups");
            }
            else if (!adapterGroups.get(adapterGroup).supports(engine)) {
                problems.add(where + " uses adapterGroup " + adapterGroup + " with the wrong kind for " + engine);
            }
            else {
                datasources.put(cid, new ServingDataSource(engine, adapterGroup, null));
            }
        });
        return datasources;
    }

    private static EngineType engine(String value)
    {
        try {
            return EngineType.valueOf(value.toUpperCase(Locale.ENGLISH));
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, Set<String>> servingGrants(JsonNode object, List<String> problems)
    {
        Map<String, Set<String>> grants = new HashMap<>();
        fields(object).forEach((account, cids) -> {
            if (cids.isArray()) {
                grants.put(account, Set.copyOf(strings(cids, "servingGrants." + account, problems)));
            }
            else {
                problems.add("servingGrants." + account + " is not a list");
            }
        });
        return grants;
    }

    // A rule needs a positive run-time limit; a cap that is null or not positive is not sent
    private static Map<String, ServingGuardRule> guardRules(JsonNode object, List<String> problems)
    {
        Map<String, ServingGuardRule> rules = new HashMap<>();
        fields(object).forEach((key, rule) -> {
            Long runTime = number(rule, "maxRunTimeSec");
            if (!rule.isObject() || runTime == null || runTime <= 0 || runTime > Integer.MAX_VALUE) {
                problems.add("guardRules." + key + " has no positive maxRunTimeSec");
                return;
            }
            Long perInstance = positive(number(rule, "maxConcurrencyPerInstance"));
            rules.put(key, new ServingGuardRule(
                    runTime.intValue(),
                    positive(number(rule, "maxRows")),
                    positive(number(rule, "maxBytes")),
                    perInstance == null ? null : (int) Math.min(Integer.MAX_VALUE, perInstance)));
        });
        return rules;
    }

    private static Long number(JsonNode object, String field)
    {
        JsonNode node = object.path(field);
        return node.isIntegralNumber() && node.canConvertToLong() ? node.asLong() : null;
    }

    private static Long positive(Long value)
    {
        return value != null && value > 0 ? value : null;
    }

    private static Map<String, JsonNode> fields(JsonNode object)
    {
        Map<String, JsonNode> fields = new HashMap<>();
        object.properties().forEach(entry -> fields.put(entry.getKey(), entry.getValue()));
        return fields;
    }

    private static String text(JsonNode object, String field)
    {
        JsonNode node = object.path(field);
        return node.isTextual() ? node.asText().trim() : "";
    }

    private static String blankToNull(String value)
    {
        return value == null || value.isBlank() ? null : value;
    }
}
