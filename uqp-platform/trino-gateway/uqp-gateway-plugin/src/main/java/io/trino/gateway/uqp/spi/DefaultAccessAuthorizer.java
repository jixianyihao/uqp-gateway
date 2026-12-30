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
import io.trino.gateway.uqp.config.PemTrust;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;
import io.uqp.authorization.TableAuthorizer;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
    private final TableAuthorizer tableAuthorizer;
    private final Cache<String, CachedIdentity> identityCache;
    private final Cache<String, EnterpriseIdentity> lastGoodIdentity;

    private record CachedIdentity(EnterpriseIdentity identity, boolean complete) {}

    public DefaultAccessAuthorizer(UqpConfig config, UqpAnalyticConfigStore configStore)
    {
        this(config, configStore, Ticker.systemTicker());
    }

    DefaultAccessAuthorizer(UqpConfig config, UqpAnalyticConfigStore configStore, Ticker ticker)
    {
        this.config = requireNonNull(config, "config is null");
        this.configStore = requireNonNull(configStore, "configStore is null");
        this.hrClient = PemTrust.configureTls(HttpClient.newBuilder().connectTimeout(config.hrTimeout()), PemTrust.DEFAULT_CA_BUNDLE).build();
        this.tableAuthorizer = new TableAuthorizer(
                PemTrust.configureTls(HttpClient.newBuilder().connectTimeout(config.authzTimeout()), PemTrust.DEFAULT_CA_BUNDLE).build(),
                config.authzUrl(), config.authzTimeout(), config.authzCacheSize(), ticker::read);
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
            roles = tableAuthorizer.roles(account);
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
                    String url = config.hrUrl().replaceAll("/+$", "") + "/employees/"
                            + URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(config.hrTimeout()).GET().build();
                    HttpResponse<String> resp = hrClient.send(req, HttpResponse.BodyHandlers.limiting(
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 1024L * 1024));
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
        // Identity can outlive a data grant. Only use the account for authorization.
        List<TableAuthorizer.Access> accesses = tables.stream()
                .map(t -> new TableAuthorizer.Access(t.permissionName(), t.schema(), t.table(), t.write()))
                .toList();
        List<TableAuthorizer.Decision> decisions = tableAuthorizer.authorize(identity.account(), accesses);
        List<TableGrantResult> results = new ArrayList<>(tables.size());
        List<String> denied = new ArrayList<>();
        for (int i = 0; i < tables.size(); i++) {
            TableAccess table = tables.get(i);
            TableAuthorizer.Decision decision = decisions.get(i);
            String name = table.tableId().fullName();
            results.add(new TableGrantResult(name, table.write(), decision.allowed(), decision.matchedRoles()));
            if (!decision.allowed()) {
                denied.add(name + "(" + (table.write() ? "WRITE" : "READ") + ")");
            }
        }
        return new AuthzDecision(denied.isEmpty(), results, denied);
    }
}
