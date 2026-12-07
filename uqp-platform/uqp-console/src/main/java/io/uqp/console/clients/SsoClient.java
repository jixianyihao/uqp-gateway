package io.uqp.console.clients;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.Json;
import io.uqp.console.http.SafeOutboundHttp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Asks the enterprise login service whether a person's token is valid, the same way the gateway does
 * (DefaultSsoTokenAuthenticator): POST form field {@code token}, answer {@code {active, sub, aud}}. A token issued to
 * another application (its {@code aud} does not contain the platform's audience) counts as inactive.
 */
public final class SsoClient
{
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    /** The outcome of one check; {@code account} is set only when the token is active. */
    public record Introspection(boolean active, String account) {}

    private final String introspectUrl;
    private final String audience;
    private final HttpClient http;

    public SsoClient(String introspectUrl, String audience, HttpClient http)
    {
        this.introspectUrl = introspectUrl;
        this.audience = audience;
        this.http = http;
    }

    public Introspection introspect(String token)
            throws IOException
    {
        if (introspectUrl == null || introspectUrl.isBlank()) {
            throw new IOException("SSO introspection URL is not configured");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(introspectUrl))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("token=" + URLEncoder.encode(token, StandardCharsets.UTF_8), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, SafeOutboundHttp.boundedString(MAX_RESPONSE_BYTES));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted during SSO introspection", e);
        }
        if (response.statusCode() != 200) {
            throw new IOException("SSO introspection returned HTTP " + response.statusCode());
        }
        JsonNode node = Json.tryParse(response.body());
        if (node == null) {
            throw new IOException("SSO introspection returned no JSON");
        }
        return read(node, audience);
    }

    /** RFC 7662 answer: active, a subject, and {@code aud} (a string or an array) containing the audience. */
    static Introspection read(JsonNode node, String audience)
    {
        String sub = node.path("sub").asText("").trim();
        boolean active = node.path("active").asBoolean(false) && !sub.isEmpty() && hasAudience(node.path("aud"), audience);
        return new Introspection(active, active ? sub : null);
    }

    static boolean hasAudience(JsonNode aud, String expected)
    {
        if (aud.isTextual()) {
            return aud.asText().equals(expected);
        }
        if (aud.isArray()) {
            for (JsonNode item : aud) {
                if (item.isTextual() && item.asText().equals(expected)) {
                    return true;
                }
            }
        }
        return false;
    }
}
