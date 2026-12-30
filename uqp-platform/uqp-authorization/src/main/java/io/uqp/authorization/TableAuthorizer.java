package io.uqp.authorization;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

/**
 * Enterprise accounts and permission names are global identifiers in the existing AuthZ protocol.
 * Engine adapters must resolve physical catalogs and enforce tenant boundaries before calling this class.
 * No workspace role, including administrator, is an input to a data decision.
 */
public final class TableAuthorizer
{
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Duration DEFAULT_TTL = Duration.ofSeconds(60);
    private static final Grant NONE = new Grant(Set.of(), Set.of());

    public record Access(String permissionName, String schema, String table, boolean write)
    {
        public Access
        {
            if (permissionName == null || permissionName.isBlank() || schema == null || schema.isBlank() ||
                    table == null || table.isBlank()) {
                throw new IllegalArgumentException("Incomplete table identity");
            }
        }

        private Table key()
        {
            return new Table(permissionName, schema, table);
        }
    }

    public record Decision(Access access, boolean allowed, List<String> matchedRoles) {}

    // Never concatenate identifiers. A quoted schema or table can contain a period.
    private record Table(String permissionName, String schema, String table) {}

    private record Grant(Set<String> read, Set<String> write) {}

    private final HttpClient client;
    private final String url;
    private final Duration timeout;
    private final Cache<String, Set<String>> roles;
    private final Cache<Table, Grant> grants;

    public TableAuthorizer(HttpClient client, String url, Duration timeout, long maxSize)
    {
        this(client, url, timeout, maxSize, DEFAULT_TTL, System::nanoTime);
    }

    public TableAuthorizer(HttpClient client, String url, Duration timeout, long maxSize, LongSupplier ticker)
    {
        this(client, url, timeout, maxSize, DEFAULT_TTL, ticker);
    }

    public TableAuthorizer(HttpClient client, String url, Duration timeout, long maxSize, Duration ttl, LongSupplier ticker)
    {
        this.client = requireNonNull(client);
        this.url = url == null ? "" : url.strip().replaceAll("/+$", "");
        this.timeout = requireNonNull(timeout);
        Duration effectiveTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? DEFAULT_TTL : ttl;
        roles = Caffeine.newBuilder().ticker(ticker::getAsLong).maximumSize(maxSize).expireAfterWrite(effectiveTtl).build();
        grants = Caffeine.newBuilder().ticker(ticker::getAsLong).maximumSize(maxSize).expireAfterWrite(effectiveTtl).build();
    }

    public void invalidateAccount(String account)
    {
        if (account != null && !account.isBlank()) {
            roles.invalidate(account);
        }
    }

    public void invalidateTable(String permissionName, String schema, String table)
    {
        if (permissionName != null && schema != null && table != null) {
            grants.invalidate(new Table(permissionName, schema, table));
        }
    }

    public void clearCache()
    {
        roles.invalidateAll();
        grants.invalidateAll();
    }

    public Set<String> roles(String account)
            throws IOException
    {
        if (account == null || account.isBlank() || account.equals(".") || account.equals("..")) {
            throw new IOException("Missing or invalid AuthZ account");
        }
        Set<String> cached = roles.getIfPresent(account);
        if (cached != null) {
            return cached;
        }
        String path = "/accounts/" + URLEncoder.encode(account, UTF_8).replace("+", "%20") + "/data-roles";
        Set<String> result = roleSet(request(path, null).path("roles"));
        roles.put(account, result);
        return result;
    }

    /** All requested accesses must be allowed. Every requested operation gets its own audit decision. */
    public List<Decision> authorize(String account, List<Access> accesses)
            throws IOException
    {
        if (accesses.isEmpty()) {
            return List.of();
        }
        Set<String> userRoles = roles(account);
        Map<Table, Grant> resolved = new HashMap<>();
        Set<Table> missing = new LinkedHashSet<>();
        for (Access access : accesses) {
            Table key = access.key();
            Grant cached = grants.getIfPresent(key);
            if (cached == null) {
                missing.add(key);
            }
            else {
                resolved.put(key, cached);
            }
        }
        if (!missing.isEmpty()) {
            Map<Table, Grant> fetched = fetchGrants(missing);
            for (Table key : missing) {
                Grant grant = fetched.getOrDefault(key, NONE);
                grants.put(key, grant);
                resolved.put(key, grant);
            }
        }

        List<Decision> decisions = new ArrayList<>(accesses.size());
        for (Access access : accesses) {
            Grant grant = resolved.getOrDefault(access.key(), NONE);
            Set<String> required = access.write() ? grant.write() : grant.read();
            List<String> matched = userRoles.stream().filter(required::contains).sorted().toList();
            decisions.add(new Decision(access, !matched.isEmpty(), matched));
        }
        return List.copyOf(decisions);
    }

    private Map<Table, Grant> fetchGrants(Set<Table> requested)
            throws IOException
    {
        JsonNode array = request("/table-grants", Map.of("tables", requested)).path("grants");
        if (!array.isArray()) {
            throw new IOException("Invalid AuthZ grants response");
        }
        Map<Table, Grant> result = new HashMap<>();
        for (JsonNode row : array) {
            Table key = new Table(row.path("permissionName").textValue(), row.path("schema").textValue(), row.path("table").textValue());
            if (!requested.contains(key)) {
                continue;
            }
            Grant grant = new Grant(optionalRoles(row, "read"), optionalRoles(row, "write"));
            result.merge(key, grant, (first, next) -> first.equals(next) ? first : NONE);
        }
        return result;
    }

    private static Set<String> optionalRoles(JsonNode row, String field)
            throws IOException
    {
        JsonNode node = row.get(field);
        return (node == null || node.isNull()) ? Set.of() : roleSet(node);
    }

    private static Set<String> roleSet(JsonNode array)
            throws IOException
    {
        if (!array.isArray()) {
            throw new IOException("Invalid AuthZ role list");
        }
        Set<String> result = new HashSet<>();
        for (JsonNode role : array) {
            if (!role.isTextual() || role.textValue().isBlank()) {
                throw new IOException("Invalid AuthZ role");
            }
            result.add(role.textValue());
        }
        return Set.copyOf(result);
    }

    private JsonNode request(String path, Object body)
            throws IOException
    {
        if (url.isBlank()) {
            throw new IOException("AuthZ URL is not configured");
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout);
            if (body != null) {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
            }
            HttpResponse<byte[]> response = client.send(builder.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofByteArray(), 4L * 1024 * 1024));
            if (response.statusCode() != 200) {
                throw new IOException("AuthZ returned HTTP " + response.statusCode());
            }
            return JSON.readTree(response.body());
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("AuthZ request interrupted", e);
        }
        catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IOException("Invalid AuthZ configuration or response", e);
        }
    }
}
