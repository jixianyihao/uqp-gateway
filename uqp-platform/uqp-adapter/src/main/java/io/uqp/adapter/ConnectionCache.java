package io.uqp.adapter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Decrypted datasource connection specs from {@code uqp-console} for one usage ({@code analytic} or
 * {@code serving}), fetched over HTTPS with the adapter's internal token. Specs live in memory only, so cached
 * datasources keep working while the console is down; known cids are re-read periodically, and the console's
 * ETag lets an unchanged connection answer 304 without sending the credentials again.
 */
public final class ConnectionCache
        implements AutoCloseable
{
    private static final Logger log = LoggerFactory.getLogger(ConnectionCache.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ConnectionSpec(
            String cid,
            String usage,
            String engine,
            String jdbcUrl,
            String endpoint,
            String username,
            String password,
            int secretVersion)
    {
        @Override
        public String toString()
        {
            // never print the password
            return "ConnectionSpec[cid=" + cid + ", usage=" + usage + ", engine=" + engine + ", jdbcUrl=" + jdbcUrl
                    + ", endpoint=" + endpoint + ", username=" + username + ", secretVersion=" + secretVersion + "]";
        }
    }

    /** A cached spec with the console's version and ETag for it. */
    private record Entry(ConnectionSpec spec, String version, String etag) {}

    private enum Outcome
    {
        FOUND, NOT_MODIFIED, MISSING
    }

    private record Fetched(Outcome outcome, Entry entry) {}

    private final String consoleBaseUrl;
    private final String usage;
    private final Supplier<String> token;
    private final HttpClient httpClient;
    private final String adapterGroup;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-adapter-conn-refresh");
        t.setDaemon(true);
        return t;
    });

    /**
     * @param token the adapter's internal token, read for every request so a rotated secret is picked up
     * @param httpClient trusts the platform CA for an https console URL
     */
    public ConnectionCache(String consoleBaseUrl, String usage, Supplier<String> token, HttpClient httpClient, Duration refreshInterval)
    {
        this(consoleBaseUrl, usage, token, httpClient, refreshInterval, null);
    }

    public ConnectionCache(String consoleBaseUrl, String usage, Supplier<String> token, HttpClient httpClient, Duration refreshInterval, String adapterGroup)
    {
        this.consoleBaseUrl = consoleBaseUrl.endsWith("/") ? consoleBaseUrl.substring(0, consoleBaseUrl.length() - 1) : consoleBaseUrl;
        this.usage = usage;
        this.token = token;
        this.httpClient = httpClient;
        this.adapterGroup = adapterGroup == null || adapterGroup.isBlank() ? null : adapterGroup.trim();
        long seconds = Math.max(1, refreshInterval.toSeconds());
        scheduler.scheduleWithFixedDelay(this::refreshKnownQuietly, seconds, seconds, TimeUnit.SECONDS);
    }

    /** An HTTP client for the console: over https it trusts only the CA certificates in caFile (LLD §8.4). */
    static HttpClient httpClient(String consoleBaseUrl, Path caFile)
            throws IOException, GeneralSecurityException
    {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2));
        if (consoleBaseUrl.toLowerCase(java.util.Locale.ENGLISH).startsWith("https:")) {
            builder.sslContext(trusting(caFile));
        }
        return builder.build();
    }

    /** A TLS context that trusts exactly the certificates in a PEM file (several during a CA rotation). */
    static SSLContext trusting(Path caFile)
            throws IOException, GeneralSecurityException
    {
        if (!Files.isRegularFile(caFile)) {
            throw new IllegalStateException("Missing CA certificate file " + caFile);
        }
        Collection<? extends Certificate> certificates;
        try (InputStream in = Files.newInputStream(caFile)) {
            certificates = CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
        if (certificates.isEmpty()) {
            throw new IllegalStateException("No CA certificate in " + caFile);
        }
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        int i = 0;
        for (Certificate certificate : certificates) {
            trust.setCertificateEntry("uqp-ca-" + i++, certificate);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    public ConnectionSpec getOrFetch(String cid)
    {
        Entry cached = entries.get(cid);
        if (cached != null) {
            return cached.spec();
        }
        Fetched fetched;
        try {
            fetched = fetch(cid, null);
        }
        catch (IOException e) {
            throw new IllegalStateException("连不上控制台，暂时取不到数据源 " + cid + " 的连接信息：" + e.getMessage(), e);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("取数据源 " + cid + " 的连接信息时被中断", e);
        }
        if (fetched.outcome() != Outcome.FOUND) {
            throw new IllegalStateException("数据源 " + cid + " 没有可用的连接配置（用途 " + usage + "）");
        }
        entries.put(cid, fetched.entry());
        return fetched.entry().spec();
    }

    /** Re-reads every known cid; stops at the first connection failure so a down console does not stall the cycle. */
    void refreshKnown()
            throws InterruptedException
    {
        for (Map.Entry<String, Entry> known : entries.entrySet()) {
            String cid = known.getKey();
            Fetched fetched;
            try {
                fetched = fetch(cid, known.getValue().etag());
            }
            catch (IOException e) {
                log.warn("Console unreachable; keeping {} cached connection specs until the next refresh: {}", entries.size(), e.toString());
                return;
            }
            if (fetched.outcome() == Outcome.FOUND) {
                Entry previous = entries.put(cid, fetched.entry());
                if (previous == null || !Objects.equals(previous.version(), fetched.entry().version())
                        || previous.spec().secretVersion() != fetched.entry().spec().secretVersion()) {
                    log.info("Connection of cid={} usage={} is now version={} secretVersion={}",
                            cid, usage, fetched.entry().version(), fetched.entry().spec().secretVersion());
                }
            }
        }
    }

    private void refreshKnownQuietly()
    {
        try {
            refreshKnown();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        catch (RuntimeException e) {
            log.warn("Connection refresh failed", e);
        }
    }

    /** Throws IOException when the console cannot be reached. */
    private Fetched fetch(String cid, String etag)
            throws IOException, InterruptedException
    {
        URI uri = URI.create(consoleBaseUrl + "/internal/v1/datasources/" + URLEncoder.encode(cid, StandardCharsets.UTF_8)
                + "/connection?usage=" + URLEncoder.encode(usage, StandardCharsets.UTF_8));
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer " + token.get())
                .GET();
        if (adapterGroup != null) {
            req.header("X-Uqp-Adapter-Pool", adapterGroup);
        }
        if (etag != null) {
            req.header("If-None-Match", etag);
        }
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() == 304 && etag != null) {
            return new Fetched(Outcome.NOT_MODIFIED, null);
        }
        if (resp.statusCode() != 200) {
            log.warn("Console connection lookup cid={} usage={} returned HTTP {}", cid, usage, resp.statusCode());
            return new Fetched(Outcome.MISSING, null);
        }
        try {
            Map<String, Object> m = MAPPER.readValue(resp.body(), new TypeReference<>() {});
            ConnectionSpec spec = new ConnectionSpec(
                    cid,
                    usage,
                    str(m.get("engine")),
                    str(m.get("jdbcUrl")),
                    str(m.get("endpoint")),
                    str(m.get("username")),
                    str(m.get("password")),
                    m.get("secretVersion") instanceof Number n ? n.intValue() : 1);
            String version = m.get("version") == null ? null : m.get("version").toString();
            return new Fetched(Outcome.FOUND, new Entry(spec, version, resp.headers().firstValue("ETag").orElse(null)));
        }
        catch (IOException e) {
            log.warn("Console connection lookup cid={} usage={} returned an unreadable body", cid, usage);
            return new Fetched(Outcome.MISSING, null);
        }
    }

    private static String str(Object o)
    {
        return o == null ? "" : o.toString();
    }

    @Override
    public void close()
    {
        scheduler.shutdownNow();
    }
}
