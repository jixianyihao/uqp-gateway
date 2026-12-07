package io.uqp.adapter;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Credentials lookup against a console stand-in over HTTPS, with the adapter's token and the console's ETag. */
class ConnectionCacheTest
{
    @TempDir
    Path dir;

    private final AtomicInteger version = new AtomicInteger(1);
    private final AtomicInteger statusOverride = new AtomicInteger(0);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger notModified = new AtomicInteger();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private TestTls tls;
    private HttpsServer console;
    private String consoleUrl;

    @BeforeEach
    void startConsole()
            throws Exception
    {
        tls = TestTls.create(dir, "console");
        console = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        console.setHttpsConfigurator(new HttpsConfigurator(tls.serverContext()));
        console.createContext("/internal/v1/datasources/", ex -> {
            calls.incrementAndGet();
            authorizations.add(ex.getRequestHeaders().getFirst("Authorization"));
            int forcedStatus = statusOverride.get();
            if (forcedStatus > 0) {
                byte[] err = ("{\"code\":\"FORCED_" + forcedStatus + "\"}").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(forcedStatus, err.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            boolean known = ex.getRequestURI().getPath().equals("/internal/v1/datasources/48/connection");
            String etag = "\"v" + version.get() + "\"";
            if (known && etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) {
                notModified.incrementAndGet();
                ex.getResponseHeaders().set("ETag", etag);
                ex.sendResponseHeaders(304, -1);
                ex.close();
                return;
            }
            byte[] body = (known
                    ? "{\"engine\":\"MYSQL\",\"jdbcUrl\":\"jdbc:mysql://db:3306/uqp_biz\",\"username\":\"biz_ro\",\"password\":\"s3cret-pw-" + version.get()
                            + "\",\"secretVersion\":" + version.get() + ",\"version\":\"v" + version.get() + "\"}"
                    : "{\"code\":\"CONNECTION_NOT_FOUND\"}").getBytes(StandardCharsets.UTF_8);
            if (known) {
                ex.getResponseHeaders().set("ETag", etag);
            }
            ex.sendResponseHeaders(known ? 200 : 404, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        console.start();
        // the certificate names localhost, as the console's names uqp-console.uqp.svc.cluster.local
        consoleUrl = "https://localhost:" + console.getAddress().getPort();
    }

    @AfterEach
    void stopConsole()
    {
        try {
            console.stop(0);
        }
        catch (RuntimeException ignored) {
            // already stopped by the test
        }
    }

    private ConnectionCache cache(String usage, Supplier<String> token)
            throws Exception
    {
        return new ConnectionCache(consoleUrl, usage, token, ConnectionCache.httpClient(consoleUrl, tls.certificatePem()), Duration.ofHours(1));
    }

    @Test
    void fetchesOverHttpsOnceAndPicksUpRotations()
            throws Exception
    {
        try (ConnectionCache cache = cache("serving", () -> "adapter-token")) {
            ConnectionCache.ConnectionSpec spec = cache.getOrFetch("48");
            assertEquals("jdbc:mysql://db:3306/uqp_biz", spec.jdbcUrl());
            assertEquals(1, spec.secretVersion());
            assertEquals("Bearer adapter-token", authorizations.getFirst());
            cache.getOrFetch("48");
            assertEquals(1, calls.get(), "served from memory");
            assertFalse(spec.toString().contains("s3cret-pw"), "the password never appears in logs");

            version.set(2);
            cache.refreshKnown();
            assertEquals(2, cache.getOrFetch("48").secretVersion());
            assertEquals("s3cret-pw-2", cache.getOrFetch("48").password());
            assertThrows(IllegalStateException.class, () -> cache.getOrFetch("49"));
        }
    }

    @Test
    void unchangedConnectionIsNotDownloadedAgain()
            throws Exception
    {
        // the console's ETag answers 304 while nothing changed
        try (ConnectionCache cache = cache("analytic", () -> "adapter-token")) {
            ConnectionCache.ConnectionSpec first = cache.getOrFetch("48");
            cache.refreshKnown();
            cache.refreshKnown();
            assertEquals(2, notModified.get());
            assertTrue(first == cache.getOrFetch("48"), "the cached spec is kept as it is");

            version.set(3);
            cache.refreshKnown();
            assertEquals(3, cache.getOrFetch("48").secretVersion());
        }
    }

    @Test
    void rotatedTokenIsUsedWithoutARestart()
            throws Exception
    {
        // The adapter token is read from its mounted file for every request
        Path tokenFile = dir.resolve("adapter");
        Files.writeString(tokenFile, "token-1\n");
        try (ConnectionCache cache = cache("serving", AdapterServer.secretFile(tokenFile, "internal API token"))) {
            cache.getOrFetch("48");
            Files.writeString(tokenFile, "token-2\n");
            cache.refreshKnown();
            assertEquals(List.of("Bearer token-1", "Bearer token-2"), authorizations);

            // a failed read while the secret is being swapped keeps the last token
            Files.delete(tokenFile);
            cache.refreshKnown();
            assertEquals("Bearer token-2", authorizations.getLast());
        }
    }

    @Test
    void consoleWithAnotherCertificateIsNotTrusted()
            throws Exception
    {
        TestTls stranger = TestTls.create(dir, "stranger");
        HttpClient client = ConnectionCache.httpClient(consoleUrl, stranger.certificatePem());
        try (ConnectionCache cache = new ConnectionCache(consoleUrl, "serving", () -> "adapter-token", client, Duration.ofHours(1))) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> cache.getOrFetch("48"));
            assertTrue(e.getMessage().contains("连不上控制台"), e.getMessage());
        }
        assertEquals(0, calls.get(), "no request reached the console");
        assertThrows(IllegalStateException.class, () -> ConnectionCache.httpClient(consoleUrl, dir.resolve("absent.crt")));
    }

    @Test
    void consoleOutageKeepsCachedConnections()
            throws Exception
    {
        try (ConnectionCache cache = cache("analytic", () -> "adapter-token")) {
            cache.getOrFetch("48");
            console.stop(0);
            cache.refreshKnown();
            assertEquals(1, cache.getOrFetch("48").secretVersion());
            assertThrows(IllegalStateException.class, () -> cache.getOrFetch("50"));
        }
    }

    @Test
    void missingSecretFilesStopTheAdapter()
            throws Exception
    {
        // No built-in token when a secret is not mounted
        assertThrows(IllegalStateException.class, () -> AdapterServer.readSecret(dir.resolve("absent"), "internal API token"));
        assertThrows(IllegalStateException.class, () -> AdapterServer.secretFile(dir.resolve("absent"), "internal API token"));
        Files.writeString(dir.resolve("empty"), " \n");
        assertThrows(IllegalStateException.class, () -> AdapterServer.readSecret(dir.resolve("empty"), "internal API token"));
        Files.writeString(dir.resolve("token"), "abc\n");
        assertEquals("abc", AdapterServer.readSecret(dir.resolve("token"), "internal API token"));
    }

    @Test
    void revokedStatusEvictsAndNotifiesListenerWhile5xxKeepsCachedSpec()
            throws Exception
    {
        List<String> evicted = new CopyOnWriteArrayList<>();
        try (ConnectionCache cache = new ConnectionCache(
                consoleUrl, "analytic", () -> "adapter-token",
                ConnectionCache.httpClient(consoleUrl, tls.certificatePem()),
                Duration.ofHours(1), null, evicted::add)) {
            assertEquals(1, cache.getOrFetch("48").secretVersion());

            // 5xx transient console error must keep cached spec and not evict
            statusOverride.set(503);
            cache.refreshKnown();
            assertTrue(evicted.isEmpty());
            assertEquals(1, cache.getOrFetch("48").secretVersion());

            statusOverride.set(500);
            cache.refreshKnown();
            assertTrue(evicted.isEmpty());
            assertEquals(1, cache.getOrFetch("48").secretVersion());

            // 403 revokes the cached spec and notifies the eviction listener
            statusOverride.set(403);
            cache.refreshKnown();
            assertEquals(List.of("48"), evicted);
            assertThrows(IllegalStateException.class, () -> cache.getOrFetch("48"));

            // Re-fetch once restored, then verify 404 also revokes and evicts
            statusOverride.set(0);
            assertEquals(1, cache.getOrFetch("48").secretVersion());
            statusOverride.set(404);
            cache.refreshKnown();
            assertEquals(List.of("48", "48"), evicted);
            assertThrows(IllegalStateException.class, () -> cache.getOrFetch("48"));
        }
    }

    @Test
    void secretVersionNeverDowngrades()
            throws Exception
    {
        try (ConnectionCache cache = cache("analytic", () -> "adapter-token")) {
            version.set(3);
            assertEquals(3, cache.getOrFetch("48").secretVersion());
            assertEquals("s3cret-pw-3", cache.getOrFetch("48").password());

            // Stale console replica serving an older secretVersion must be ignored
            version.set(2);
            cache.refreshKnown();
            assertEquals(3, cache.getOrFetch("48").secretVersion());
            assertEquals("s3cret-pw-3", cache.getOrFetch("48").password());

            // Higher version still applies
            version.set(4);
            cache.refreshKnown();
            assertEquals(4, cache.getOrFetch("48").secretVersion());
            assertEquals("s3cret-pw-4", cache.getOrFetch("48").password());
        }
    }
}
