package io.uqp.console.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;
import io.uqp.console.http.SafeOutboundHttp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Reads a Trino coordinator's {@code node.environment} from {@code GET /v1/info}, which Trino answers without a login.
 * The console writes a cluster's backstop tree under that environment (LLD 8.3).
 */
public final class TrinoInfoClient
{
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    private final HttpClient http;

    public TrinoInfoClient(HttpClient http)
    {
        this.http = http;
    }

    /** The environment the coordinator at baseUrl reports. */
    public String environment(String baseUrl)
            throws IOException
    {
        URI uri = URI.create(baseUrl.replaceAll("/+$", "") + "/v1/info");
        SafeOutboundHttp.validateOutboundUri(uri);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, SafeOutboundHttp.boundedString(MAX_RESPONSE_BYTES));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading " + baseUrl + "/v1/info", e);
        }
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " from " + baseUrl + "/v1/info");
        }
        JsonNode info = Json.tryParse(response.body());
        String environment = info == null ? null : info.path("environment").asText(null);
        if (environment == null || environment.isBlank()) {
            throw new IOException("no environment in " + baseUrl + "/v1/info");
        }
        return environment.trim();
    }
}
