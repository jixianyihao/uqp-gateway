package io.trino.cli.bd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.hash.Hashing;
import io.trino.client.uri.HttpClientFactory;
import io.trino.client.uri.TrinoUri;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.trino.client.UserAgentBuilder.createUserAgent;

/**
 * The gateway's datasource directory (GET /uqp/v1/catalogs, LLD 2.3), scoped to the origin and credentials.
 * It maps --cid to a catalog and fills in the engine of history entries.
 */
public final class BdCatalogClient
{
    static final Duration CACHE_TTL = Duration.ofHours(1);
    static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final String USER_AGENT = createUserAgent("bd-cli");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One row of the directory: a catalog of a datasource. */
    public static final class Entry
    {
        public String cid;
        public String catalog;
        public String name;
        public String engine;
        public String dialect;
    }

    /** Thrown for a non-200 answer; the message is the gateway's own reason. */
    public static final class GatewayException
            extends IOException
    {
        GatewayException(String message)
        {
            super(message);
        }
    }

    private BdCatalogClient() {}

    /** Fetches the directory with the caller's token and refreshes the cache. */
    public static List<Entry> fetch(TrinoUri uri)
            throws IOException
    {
        return fetch(uri, 10);
    }

    private static List<Entry> fetch(TrinoUri uri, int timeoutSeconds)
            throws IOException
    {
        OkHttpClient client = HttpClientFactory.toHttpClientBuilder(uri, USER_AGENT)
                .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .build();
        try {
            HttpUrl url = HttpUrl.get(origin(uri.getHttpUri())).newBuilder().encodedPath("/uqp/v1/catalogs").build();
            Request request = new Request.Builder().url(url).get().build();
            try (Response response = client.newCall(request).execute()) {
                String body = readBody(response, MAX_RESPONSE_BYTES);
                if (response.code() != 200) {
                    throw new GatewayException(BdCli.gatewayRejection(response.code(), body));
                }
                List<Entry> entries = parse(body);
                writeCache(uri, entries);
                return entries;
            }
        }
        finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    private static String readBody(Response response, int maxBytes)
            throws IOException
    {
        ResponseBody responseBody = response.body();
        if (responseBody == null) {
            return "";
        }
        try (InputStream in = responseBody.byteStream()) {
            return readBody(in, responseBody.contentLength(), maxBytes);
        }
    }

    static String readBody(InputStream in, long contentLength, int maxBytes)
            throws IOException
    {
        if (contentLength > maxBytes) {
            throw new IOException("网关返回的数据源目录过大（超过 " + maxBytes + " 字节）");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("网关返回的数据源目录过大（超过 " + maxBytes + " 字节）");
            }
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Accepts the directory as a JSON array, or as {"datasources": [...]}. */
    static List<Entry> parse(String body)
            throws IOException
    {
        JsonNode root = MAPPER.readTree(body);
        JsonNode rows = root != null && root.has("datasources") ? root.get("datasources") : root;
        if (rows == null || !rows.isArray()) {
            throw new IOException("网关返回的数据源目录不是 JSON 数组");
        }
        List<Entry> entries = new ArrayList<>();
        for (JsonNode row : rows) {
            Entry entry = new Entry();
            entry.cid = row.path("cid").asText();
            entry.catalog = row.hasNonNull("catalog") ? row.get("catalog").asText()
                    : row.path("catalogs").path(0).asText("c" + entry.cid);
            entry.name = row.path("name").asText(null);
            entry.engine = row.path("engine").asText(null);
            entry.dialect = row.hasNonNull("dialect") ? row.get("dialect").asText()
                    : (entry.engine == null ? null : entry.engine.toLowerCase(Locale.ROOT));
            entries.add(entry);
        }
        return entries;
    }

    /**
     * --cid: a number becomes "c" + cid, except that a Trino datasource is reached by its own (first)
     * catalog; anything else is already a catalog name. Unknown numbers are looked up once at the gateway.
     */
    static String catalogFor(String cid, Supplier<TrinoUri> uri)
    {
        return catalogFor(cid, uri, false);
    }

    /** Old history has only a datasource. Its first listed catalog need not be the one that ran the query. */
    static String replayCatalog(String cid, String catalog, Supplier<TrinoUri> uri)
    {
        return catalog == null ? catalogFor(BdHistoryStore.normalizeCid(cid), uri, true) : catalog;
    }

    private static String catalogFor(String cid, Supplier<TrinoUri> uri, boolean replay)
    {
        String value = cid.strip();
        if (!value.matches("\\d+")) {
            return value;
        }
        TrinoUri endpoint;
        try {
            endpoint = uri.get();
            if (endpoint == null) {
                return "c" + value;
            }
        }
        catch (RuntimeException unavailable) {
            return "c" + value;
        }
        List<Entry> entries = readCache(endpoint, true);
        if (find(entries, value).isEmpty()) {
            try {
                entries = fetch(endpoint);
            }
            catch (IOException | RuntimeException unavailable) {
                // the gateway reports an unknown catalog itself; a stale cache is still a good guess
                entries = readCache(endpoint, false);
            }
        }
        if (replay && entries.stream()
                .filter(e -> value.equals(e.cid) && "TRINO".equalsIgnoreCase(e.engine))
                .map(e -> e.catalog.toLowerCase(Locale.ROOT))
                .distinct().limit(2).count() > 1) {
            throw new IllegalArgumentException("数据源 " + value + " 有多个 catalog，这条记录没有保存原 catalog，请用 --catalog 明确指定");
        }
        return find(entries, value).filter(e -> "TRINO".equalsIgnoreCase(e.engine))
                .map(e -> e.catalog)
                .orElse("c" + value);
    }

    /** The datasource behind a session catalog: "c48" is 48, others come from the cached directory. */
    static Optional<String> cidOf(TrinoUri server, Optional<String> catalog)
    {
        if (catalog.isEmpty() || catalog.get().isBlank()) {
            return Optional.empty();
        }
        String name = catalog.get().strip();
        if (name.matches("[cC]\\d+")) {
            return Optional.of(name.substring(1));
        }
        return match(readCache(server, false), name).map(e -> e.cid);
    }

    static Optional<String> engineOf(TrinoUri server, String cid)
    {
        return find(readCache(server, false), cid).map(e -> e.engine);
    }

    /** A successful agent query can resolve its metadata once, independently of the statement transport. */
    static Optional<Entry> resolve(TrinoUri server, String catalog)
    {
        if (server == null || server.getAccessToken().filter(token -> !token.isBlank()).isEmpty()) {
            return Optional.empty();
        }
        try {
            List<Entry> entries = readCache(server, true);
            String name = catalog.strip();
            if (entries.stream().noneMatch(e -> name.equalsIgnoreCase(e.catalog))) {
                entries = fetch(server, 2);
            }
            return match(entries, name);
        }
        catch (IOException | RuntimeException unavailable) {
            // Never resubmit a statement or substitute a stale mapping to repair a receipt.
            return Optional.empty();
        }
    }

    private static Optional<Entry> match(List<Entry> entries, String name)
    {
        Entry match = null;
        for (Entry entry : entries) {
            if (name.equalsIgnoreCase(entry.catalog)) {
                if (match != null || entry.cid.isBlank() || entry.engine == null || entry.engine.isBlank()) {
                    return Optional.empty();
                }
                match = entry;
            }
        }
        return Optional.ofNullable(match);
    }

    private static Optional<Entry> find(List<Entry> entries, String cid)
    {
        return entries.stream().filter(e -> cid.equals(e.cid)).findFirst();
    }

    static String origin(URI server)
    {
        HttpUrl url = HttpUrl.get(server);
        return new HttpUrl.Builder().scheme(url.scheme()).host(url.host()).port(url.port()).build().toString();
    }

    static Optional<Path> cacheFile(TrinoUri uri)
    {
        // Do not consume older origin-only directories or give unauthenticated sessions a shared cache.
        if (uri == null) {
            return Optional.empty();
        }
        return uri.getAccessToken().filter(token -> !token.isBlank()).map(token -> {
            String scope = String.join("\0", origin(uri.getHttpUri()), uri.getUser().orElse(""), uri.getSessionUser().orElse(""), token);
            String key = Hashing.sha256().hashString(scope, StandardCharsets.UTF_8).toString();
            return BdEnv.home().resolve("catalogs-" + key + ".json");
        });
    }

    private static List<Entry> readCache(TrinoUri server, boolean freshOnly)
    {
        if (server == null) {
            return List.of();
        }
        try {
            Path file = cacheFile(server).orElse(null);
            if (file == null || !Files.isRegularFile(file)) {
                return List.of();
            }
            JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
            long age = System.currentTimeMillis() - root.path("fetchedAt").asLong();
            if (freshOnly && (age < 0 || age > CACHE_TTL.toMillis())) {
                return List.of();
            }
            return parse(root.path("entries").toString());
        }
        catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
    }

    private static void writeCache(TrinoUri server, List<Entry> entries)
    {
        try {
            Optional<Path> file = cacheFile(server);
            if (file.isEmpty()) {
                return;
            }
            BdFiles.directory(BdEnv.home());
            ObjectNode root = MAPPER.createObjectNode();
            root.put("fetchedAt", System.currentTimeMillis());
            root.set("entries", MAPPER.valueToTree(entries));
            BdFiles.writeString(file.get(), MAPPER.writeValueAsString(root));
        }
        catch (IOException | RuntimeException ignored) {
            // the cache only saves a request next time
        }
    }
}
