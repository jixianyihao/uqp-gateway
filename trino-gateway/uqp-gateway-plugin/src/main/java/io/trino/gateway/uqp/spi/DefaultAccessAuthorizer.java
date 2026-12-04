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
package io.trino.gateway.uqp.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.config.UqpModels.TableId;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;

public class DefaultAccessAuthorizer
        implements AccessAuthorizer
{
    private static final Logger log = Logger.get(DefaultAccessAuthorizer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // A complete identity is reused for 5 minutes; one built after a failed HR or role lookup only for a few seconds
    private static final Duration IDENTITY_TTL = Duration.ofMinutes(5);
    private static final Duration INCOMPLETE_IDENTITY_TTL = Duration.ofSeconds(10);
    private static final Duration LAST_GOOD_IDENTITY_TTL = Duration.ofHours(1);

    private final UqpConfig config;
    private final UqpAnalyticConfigStore configStore;
    private final HttpClient hrClient;
    private final HttpClient authzClient;
    private final Cache<String, CachedIdentity> identityCache;
    private final Cache<String, EnterpriseIdentity> lastGoodIdentity;
    private final Cache<String, Set<String>> rolesCache;
    private final Cache<TableId, TableGrantEntry> tableGrantCache;

    private record TableGrantEntry(Set<String> readRoles, Set<String> writeRoles) {}

    private static final TableGrantEntry NO_GRANT = new TableGrantEntry(Set.of(), Set.of());

    private record CachedIdentity(EnterpriseIdentity identity, boolean complete) {}

    public DefaultAccessAuthorizer(UqpConfig config, UqpAnalyticConfigStore configStore)
    {
        this(config, configStore, Ticker.systemTicker());
    }

    DefaultAccessAuthorizer(UqpConfig config, UqpAnalyticConfigStore configStore, Ticker ticker)
    {
        this.config = requireNonNull(config, "config is null");
        this.configStore = requireNonNull(configStore, "configStore is null");
        this.hrClient = HttpClient.newBuilder().connectTimeout(config.hrTimeout()).build();
        this.authzClient = HttpClient.newBuilder().connectTimeout(config.authzTimeout()).build();
        this.identityCache = Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(config.identityCacheSize())
                .expireAfter(Expiry.writing((String _, CachedIdentity cached) -> cached.complete() ? IDENTITY_TTL : INCOMPLETE_IDENTITY_TTL))
                .build();
        this.lastGoodIdentity = Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(config.identityCacheSize())
                .expireAfterWrite(LAST_GOOD_IDENTITY_TTL)
                .build();
        this.rolesCache = Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(config.authzCacheSize())
                .expireAfterWrite(Duration.ofSeconds(60))
                .build();
        this.tableGrantCache = Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(config.authzCacheSize())
                .expireAfterWrite(Duration.ofSeconds(60))
                .build();
    }

    /**
     * The account's enterprise identity for resource-group matching. When the HR or role lookup fails, the last
     * complete identity of the account is used if there is one; either way the result is retried within seconds
     * instead of steering the account into the wrong resource group for minutes (HLD 2.4 item 6).
     */
    @Override
    public EnterpriseIdentity resolveIdentity(String account, AccountType accountType, String workload)
    {
        String cacheKey = accountType.name() + ":" + account;
        CachedIdentity cached = identityCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached.identity();
        }
        boolean complete = true;
        Set<String> roles;
        try {
            roles = fetchDataRoles(account);
        }
        catch (IOException | RuntimeException e) {
            log.warn("Role lookup failed for %s: %s", account, e.getMessage());
            roles = Set.of();
            complete = false;
        }
        EnterpriseIdentity resolved;
        if (accountType == AccountType.SERVICE) {
            ServiceAccountMeta sa = configStore.getSnapshot().serviceAccounts().get(account);
            resolved = new EnterpriseIdentity(
                    account,
                    AccountType.SERVICE,
                    null,
                    sa != null ? sa.deptPath() : List.of(),
                    sa != null ? sa.ownerType() : null,
                    sa != null ? sa.ownerId() : null,
                    sa != null ? sa.workload() : workload,
                    roles,
                    Map.of());
        }
        else {
            String empId = null;
            List<String> deptPath = List.of();
            if (!config.hrUrl().isBlank()) {
                try {
                    String url = config.hrUrl().replaceAll("/+$", "") + "/employees/" + URLEncoder.encode(account, StandardCharsets.UTF_8);
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(config.hrTimeout()).GET().build();
                    HttpResponse<String> resp = hrClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (resp.statusCode() == 200) {
                        JsonNode n = MAPPER.readTree(resp.body());
                        empId = n.path("employeeId").asText(null);
                        List<String> dp = new ArrayList<>();
                        n.path("deptPath").forEach(e -> {
                            if (!e.isNull() && !e.asText().isBlank()) {
                                dp.add(e.asText());
                            }
                        });
                        deptPath = List.copyOf(dp);
                    }
                    else if (resp.statusCode() != 404) {
                        // 404: HR does not know the account, a definite answer; anything else is a failed lookup
                        throw new IOException("HR returned HTTP " + resp.statusCode());
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    complete = false;
                }
                catch (Exception e) {
                    log.warn("HR lookup failed for %s (%s); dept marked unknown", account, e.getMessage());
                    complete = false;
                }
            }
            resolved = new EnterpriseIdentity(account, AccountType.PERSON, empId, deptPath, null, null, "ADHOC", roles, Map.of());
        }
        if (complete) {
            lastGoodIdentity.put(cacheKey, resolved);
        }
        else {
            EnterpriseIdentity lastGood = lastGoodIdentity.getIfPresent(cacheKey);
            if (lastGood != null) {
                resolved = lastGood;
            }
        }
        identityCache.put(cacheKey, new CachedIdentity(resolved, complete));
        return resolved;
    }

    @Override
    public AuthzDecision authorizeTables(EnterpriseIdentity identity, List<TableAccess> tables)
            throws IOException
    {
        if (tables.isEmpty()) {
            return new AuthzDecision(true, List.of(), List.of());
        }
        Set<String> userRoles = fetchDataRoles(identity.account());
        List<TableAccess> missing = new ArrayList<>();
        Map<TableId, TableGrantEntry> grantMap = new HashMap<>();

        for (TableAccess ta : tables) {
            TableId key = ta.tableId();
            TableGrantEntry entry = tableGrantCache.getIfPresent(key);
            if (entry != null) {
                grantMap.put(key, entry);
            }
            else {
                missing.add(ta);
            }
        }
        if (!missing.isEmpty()) {
            Map<TableId, TableGrantEntry> fetched = fetchTableGrants(missing);
            for (TableAccess access : missing) {
                TableId key = access.tableId();
                TableGrantEntry entry = fetched.get(key);
                if (entry != null) {
                    tableGrantCache.put(key, entry);
                    grantMap.put(key, entry);
                }
            }
        }

        List<TableGrantResult> results = new ArrayList<>();
        List<String> denied = new ArrayList<>();
        for (TableAccess ta : tables) {
            TableId key = ta.tableId();
            TableGrantEntry entry = grantMap.getOrDefault(key, NO_GRANT);
            Set<String> requiredRoles = ta.write() ? entry.writeRoles() : entry.readRoles();
            List<String> matched = userRoles.stream().filter(requiredRoles::contains).sorted().toList();
            boolean ok = !matched.isEmpty();
            results.add(new TableGrantResult(key.fullName(), ta.write(), ok, matched));
            if (!ok) {
                denied.add(key.fullName() + "(" + (ta.write() ? "WRITE" : "READ") + ")");
            }
        }
        return new AuthzDecision(denied.isEmpty(), results, denied);
    }

    private Set<String> fetchDataRoles(String account)
            throws IOException
    {
        Set<String> cached = rolesCache.getIfPresent(account);
        if (cached != null) {
            return cached;
        }
        if (config.authzUrl().isBlank()) {
            throw new IOException("Authz URL is not configured");
        }
        String url = config.authzUrl().replaceAll("/+$", "") + "/accounts/" + URLEncoder.encode(account, StandardCharsets.UTF_8) + "/data-roles";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(config.authzTimeout()).GET().build();
        try {
            HttpResponse<String> resp = authzClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IOException("Authz data-roles returned HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            Set<String> roles = new HashSet<>();
            root.path("roles").forEach(r -> roles.add(r.asText()));
            Set<String> immutable = Set.copyOf(roles);
            rolesCache.put(account, immutable);
            return immutable;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Authz data-roles interrupted", e);
        }
    }

    private Map<TableId, TableGrantEntry> fetchTableGrants(List<TableAccess> tables)
            throws IOException
    {
        if (config.authzUrl().isBlank()) {
            throw new IOException("Authz URL is not configured");
        }
        List<Map<String, String>> reqTables = tables.stream()
                .map(t -> Map.of("permissionName", t.permissionName(), "schema", t.schema(), "table", t.table()))
                .toList();
        String body = MAPPER.writeValueAsString(Map.of("tables", reqTables));
        String url = config.authzUrl().replaceAll("/+$", "") + "/table-grants";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(config.authzTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = authzClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IOException("Authz table-grants returned HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            Map<TableId, TableGrantEntry> out = new HashMap<>();
            for (JsonNode g : root.path("grants")) {
                if (!g.path("permissionName").isTextual() || !g.path("schema").isTextual() || !g.path("table").isTextual()) {
                    continue;
                }
                TableId key = new TableId(g.get("permissionName").textValue(), g.get("schema").textValue(), g.get("table").textValue());
                Set<String> read = new HashSet<>();
                g.path("read").forEach(n -> read.add(n.asText()));
                Set<String> write = new HashSet<>();
                g.path("write").forEach(n -> write.add(n.asText()));
                out.merge(key, new TableGrantEntry(Set.copyOf(read), Set.copyOf(write)),
                        (first, duplicate) -> first.equals(duplicate) ? first : NO_GRANT);
            }
            return out;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Authz table-grants interrupted", e);
        }
    }

}
