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
package io.trino.gateway.uqp.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.trino.gateway.uqp.config.UqpConfig;
import jakarta.annotation.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static java.util.Objects.requireNonNull;

public class ExternalSqlParserClient
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ParsedTable(String schema, String table, boolean write) {}

    public record ExternalParseResult(
            boolean ok,
            String errorCode,
            String errorMessage,
            String statementType,
            boolean readOnly,
            List<ParsedTable> tables) {}

    private record ParsedAnswer(ExternalParseResult result, boolean retryable) {}

    private final UqpConfig config;
    @Nullable
    private final URI analyzeUri;
    private final HttpClient httpClient;
    private final Cache<String, ExternalParseResult> parseCache;

    public ExternalSqlParserClient(UqpConfig config)
    {
        this.config = requireNonNull(config, "config is null");
        String baseUrl = config.parserUrl();
        this.analyzeUri = baseUrl.isBlank() ? null : URI.create(stripTrailingSlashes(baseUrl) + "/v1/analyze");
        this.httpClient = HttpClient.newBuilder().connectTimeout(config.parserTimeout()).build();
        this.parseCache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(Duration.ofMinutes(15))
                .build();
    }

    public ExternalParseResult analyze(String dialect, String sql, String defaultSchema)
            throws IOException
    {
        return analyze(dialect, sql, defaultSchema, null);
    }

    public ExternalParseResult analyze(String dialect, String sql, String defaultSchema, @Nullable String precomputedSqlHash)
            throws IOException
    {
        if (sql.length() > 512 * 1024) {
            return new ExternalParseResult(false, "SQL_TOO_LONG", "SQL 超过 512KB 上限", "UNKNOWN", false, List.of());
        }
        String cacheKey = null;
        if (sql.length() <= config.parseCacheMaxSqlChars()) {
            String hash = (precomputedSqlHash != null && !precomputedSqlHash.isEmpty()) ? precomputedSqlHash : sha256(sql);
            cacheKey = dialect + ":" + (defaultSchema == null ? "" : defaultSchema) + ":" + hash;
            ExternalParseResult cached = parseCache.getIfPresent(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        if (analyzeUri == null) {
            throw new IOException("uqp-sql-parser URL is not configured");
        }
        String body = MAPPER.writeValueAsString(Map.of(
                "dialect", dialect,
                "sql", sql,
                "defaultSchema", defaultSchema == null ? "" : defaultSchema));
        HttpRequest req = HttpRequest.newBuilder(analyzeUri)
                .timeout(config.parserTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IOException("uqp-sql-parser returned HTTP " + resp.statusCode());
            }
            ParsedAnswer parsed = parseAnswer(resp.body());
            ExternalParseResult result = parsed.result();
            // A retryable failure (the parser's time budget) must not stick for the cache lifetime
            if (cacheKey != null && (result.ok() || !parsed.retryable())) {
                parseCache.put(cacheKey, result);
            }
            return result;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("uqp-sql-parser interrupted", e);
        }
    }

    /**
     * Reads the parser's answer. A missing or malformed field is a broken contract (IOException, answered as 503),
     * never a default: an absent readOnly or access must not turn a write into a read.
     */
    static ExternalParseResult parseResponse(String body)
            throws IOException
    {
        return parseAnswer(body).result();
    }

    private static ParsedAnswer parseAnswer(String body)
            throws IOException
    {
        JsonNode root = MAPPER.readTree(body);
        if (root == null || !root.path("ok").isBoolean()) {
            throw new IOException("uqp-sql-parser answer has no boolean 'ok'");
        }
        if (!root.path("ok").asBoolean()) {
            String code = root.path("errorCode").asText("");
            ExternalParseResult failed = new ExternalParseResult(
                    false,
                    code.isBlank() ? "PARSE_INCOMPLETE" : code,
                    root.path("errorMessage").asText("SQL 没有通过解析检查"),
                    "UNKNOWN",
                    false,
                    List.of());
            return new ParsedAnswer(failed, root.path("retryable").asBoolean(false));
        }
        JsonNode statementType = root.path("statementType");
        JsonNode readOnly = root.path("readOnly");
        JsonNode tables = root.path("tables");
        if (!statementType.isTextual() || statementType.asText().isBlank() || !readOnly.isBoolean() || !tables.isArray()) {
            throw new IOException("uqp-sql-parser answer lacks statementType, readOnly or tables");
        }
        List<ParsedTable> parsed = new ArrayList<>(tables.size());
        for (JsonNode t : tables) {
            String access = t.path("access").asText("");
            if (!"READ".equals(access) && !"WRITE".equals(access)) {
                throw new IOException("uqp-sql-parser answer has a table without READ or WRITE access");
            }
            String table = t.path("table").asText("");
            if (table.isBlank()) {
                throw new IOException("uqp-sql-parser answer has a table without a name");
            }
            parsed.add(new ParsedTable(t.path("schema").asText(""), table, "WRITE".equals(access)));
        }
        return new ParsedAnswer(
                new ExternalParseResult(true, null, null, statementType.asText().toUpperCase(Locale.ENGLISH), readOnly.asBoolean(), List.copyOf(parsed)),
                false);
    }

    private static String stripTrailingSlashes(String url)
    {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private static String sha256(String s)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
