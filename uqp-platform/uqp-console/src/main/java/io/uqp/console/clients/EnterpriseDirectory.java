package io.uqp.console.clients;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;
import io.uqp.console.http.SafeOutboundHttp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The enterprise facts that grouping rules look at, fetched from the same services the gateway uses
 * (DefaultAccessAuthorizer): data roles from the permission center and a person's department path from HR.
 */
public final class EnterpriseDirectory
{
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    static final int MAX_RESPONSE_BYTES = 256 * 1024;

    private final String hrUrl;
    private final String authzUrl;
    private final HttpClient http;

    public EnterpriseDirectory(String hrUrl, String authzUrl, HttpClient http)
    {
        this.hrUrl = trimSlash(hrUrl);
        this.authzUrl = trimSlash(authzUrl);
        this.http = http;
    }

    /** {@code GET <authz>/accounts/{account}/data-roles} → {@code {"roles": [...]}}. */
    public Set<String> dataRoles(String account)
            throws IOException
    {
        if (authzUrl.isEmpty()) {
            throw new IOException("permission center URL is not configured");
        }
        checkSafeSegment(account);
        HttpResponse<String> response = get(authzUrl + "/accounts/" + GatewayClient.encode(account) + "/data-roles");
        if (response.statusCode() != 200) {
            throw new IOException("permission center returned HTTP " + response.statusCode());
        }
        JsonNode node = Json.tryParse(response.body());
        Set<String> roles = new LinkedHashSet<>();
        if (node != null) {
            node.path("roles").forEach(r -> roles.add(r.asText()));
        }
        return roles;
    }

    /** {@code GET <hr>/employees/{account}} → {@code deptPath}; empty when HR does not know the person. */
    public Optional<List<String>> deptPath(String account)
            throws IOException
    {
        if (hrUrl.isEmpty()) {
            throw new IOException("HR URL is not configured");
        }
        checkSafeSegment(account);
        HttpResponse<String> response = get(hrUrl + "/employees/" + GatewayClient.encode(account));
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new IOException("HR returned HTTP " + response.statusCode());
        }
        JsonNode node = Json.tryParse(response.body());
        if (node == null || !node.path("deptPath").isArray()) {
            throw new IOException("HR response missing department path");
        }
        List<String> path = new ArrayList<>();
        for (JsonNode department : node.get("deptPath")) {
            if (!department.isTextual() || department.textValue().isBlank()) {
                throw new IOException("HR response contains an invalid department");
            }
            path.add(department.textValue());
        }
        return Optional.of(List.copyOf(path));
    }

    private static void checkSafeSegment(String account)
            throws IOException
    {
        if (account == null || account.isBlank()) {
            throw new IOException("account is blank");
        }
        String trimmed = account.trim();
        if (".".equals(trimmed) || "..".equals(trimmed) || trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IOException("invalid account path segment");
        }
    }

    private HttpResponse<String> get(String url)
            throws IOException
    {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
        try {
            return http.send(request, SafeOutboundHttp.boundedString(MAX_RESPONSE_BYTES));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static String trimSlash(String url)
    {
        return url == null ? "" : url.trim().replaceAll("/+$", "");
    }
}
