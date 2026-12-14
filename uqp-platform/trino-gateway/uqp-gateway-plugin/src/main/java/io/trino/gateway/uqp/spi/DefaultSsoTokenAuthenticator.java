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
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.PemTrust;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.spi.UqpSpis.PersonTokenValidation;
import io.trino.gateway.uqp.spi.UqpSpis.TokenAuthenticator;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static java.util.Objects.requireNonNull;

/**
 * Default person-token check: RFC 7662 introspection at the enterprise SSO (LLD 2.9).
 */
public class DefaultSsoTokenAuthenticator
        implements TokenAuthenticator
{
    private static final Logger log = Logger.get(DefaultSsoTokenAuthenticator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final PersonTokenValidation INACTIVE = new PersonTokenValidation(false, null, null);

    private final UqpConfig config;
    private final HttpClient httpClient;

    public DefaultSsoTokenAuthenticator(UqpConfig config)
    {
        this.config = requireNonNull(config, "config is null");
        this.httpClient = PemTrust.configureTls(HttpClient.newBuilder().connectTimeout(config.ssoTimeout()), PemTrust.DEFAULT_CA_BUNDLE).build();
    }

    @Override
    public PersonTokenValidation validatePersonToken(String rawToken)
            throws IOException
    {
        if (config.ssoIntrospectionUrl().isBlank()) {
            throw new IOException("SSO introspection URL is not configured");
        }
        String form = "token=" + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(config.ssoIntrospectionUrl()))
                .timeout(config.ssoTimeout())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IOException("SSO introspection returned HTTP " + resp.statusCode());
            }
            JsonNode node = MAPPER.readTree(resp.body());
            if (!node.path("active").asBoolean(false)) {
                return INACTIVE;
            }
            // HLD 3.1: only tokens the SSO issued to this platform are accepted, not ones issued to other applications
            if (!hasAudience(node.path("aud"), config.ssoAudience())) {
                log.debug("Rejecting SSO token whose audience is not %s", config.ssoAudience());
                return INACTIVE;
            }
            String sub = node.path("sub").asText("");
            long exp = node.path("exp").asLong(Instant.now().plusSeconds(1800).getEpochSecond());
            return new PersonTokenValidation(!sub.isBlank(), sub, Instant.ofEpochSecond(exp));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SSO introspection interrupted", e);
        }
    }

    /**
     * True when the introspection "aud" (a string or an array of strings, RFC 7662) contains the expected audience.
     */
    static boolean hasAudience(JsonNode aud, String expected)
    {
        if (aud.isTextual()) {
            return expected.equals(aud.asText());
        }
        if (aud.isArray()) {
            for (JsonNode item : aud) {
                if (item.isTextual() && expected.equals(item.asText())) {
                    return true;
                }
            }
        }
        return false;
    }
}
