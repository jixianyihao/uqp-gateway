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
package io.trino.gateway.uqp.config;

import com.google.common.annotations.VisibleForTesting;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.ServingSnapshotParser.InvalidSnapshotException;
import io.trino.gateway.uqp.config.ServingSnapshotParser.Parsed;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.weakref.jmx.MBeanExport;
import org.weakref.jmx.MBeanExporter;
import org.weakref.jmx.Managed;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/**
 * The website entry's configuration (LLD 2.7 item 3): no config database, no Redis.
 * <p>
 * Every 30 s it pulls {@code GET /internal/v1/serving/snapshot} from the console over HTTPS (trusting the platform CA
 * bundle, with the serving gateway's own internal token) and keeps the last accepted answer in the cache file on a
 * persistent volume. At start it uses that cache, else the seed file, so a restart while the console is down serves the
 * last configuration the console gave, not the seed. Nothing is used before {@link ServingSnapshotParser} accepted it.
 * With {@code uqp.serving.snapshot-source=file} it reads only the seed file (a mounted ConfigMap), every cycle.
 */
public class UqpServingSnapshotStore
{
    private static final Logger log = Logger.get(UqpServingSnapshotStore.class);
    /** The platform CA bundle ({@code uqp-ca-bundle}); it may hold two roots while the CA rotates. */
    static final Path DEFAULT_CA_BUNDLE = Path.of("/etc/uqp/ca/ca.crt");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);

    /** Where the snapshot in use came from. */
    public enum Source
    {
        CONSOLE,
        CACHE,
        SEED,
        FILE
    }

    /** The snapshot in use and when it was last confirmed by its source. */
    private record Current(ServingSnapshot snapshot, Source source, long syncedAtMillis) {}

    private final UqpConfig config;
    private final HttpClient httpClient;
    private final AtomicReference<Current> current = new AtomicReference<>();
    private final AtomicReference<String> lastEtag = new AtomicReference<>("");
    private final AtomicLong reloadFailures = new AtomicLong();
    private final AtomicLong problemCount = new AtomicLong();
    private final AtomicReference<Set<String>> reportedProblems = new AtomicReference<>(Set.of());
    private final AtomicReference<String> lastFailure = new AtomicReference<>("");
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-serving-snapshot-reload");
        t.setDaemon(true);
        return t;
    });
    private volatile MBeanExport mbeanExport;

    public UqpServingSnapshotStore(UqpConfig config)
    {
        this(config, DEFAULT_CA_BUNDLE);
    }

    @VisibleForTesting
    UqpServingSnapshotStore(UqpConfig config, Path caBundle)
    {
        this.config = requireNonNull(config, "config is null");
        this.httpClient = buildHttpClient(requireNonNull(caBundle, "caBundle is null"));
    }

    @PostConstruct
    public void start()
    {
        if (!isFileMode() && !config.servingSnapshotUrl().isBlank() && !config.servingSnapshotUrl().startsWith("https://")) {
            log.warn("uqp.serving.snapshot-url is not HTTPS; the serving token is sent in clear text: %s", config.servingSnapshotUrl());
        }
        loadLocalCopy();
        refreshQuietly();
        long periodSec = Math.max(5L, config.configReloadInterval().toSeconds());
        var _ = scheduler.scheduleWithFixedDelay(this::refreshQuietly, periodSec, periodSec, TimeUnit.SECONDS);
        try {
            // LLD 9.1: uqp_serving_snapshot_age_seconds, scraped through JMX
            mbeanExport = MBeanExporter.withPlatformMBeanServer().exportWithGeneratedName(this);
        }
        catch (RuntimeException e) {
            log.warn(e, "Could not export UQP serving snapshot metrics");
        }
    }

    @PreDestroy
    public void stop()
    {
        scheduler.shutdownNow();
        MBeanExport export = mbeanExport;
        if (export != null) {
            export.unexport();
        }
    }

    /**
     * The snapshot in use, or an empty one (which admits nobody) before the first accepted snapshot.
     */
    public ServingSnapshot getSnapshot()
    {
        Current c = current.get();
        return c == null ? ServingSnapshot.EMPTY : c.snapshot();
    }

    /**
     * Whether an accepted snapshot is in use (readiness, LLD 2.8).
     */
    public boolean isLoaded()
    {
        return current.get() != null;
    }

    public Optional<Source> getSource()
    {
        return Optional.ofNullable(current.get()).map(Current::source);
    }

    /**
     * Seconds since the snapshot in use was last confirmed: by the console, or when the cache or seed file was written.
     * -1 before the first accepted snapshot.
     */
    @Managed
    public long getSnapshotAgeSeconds()
    {
        Current c = current.get();
        return c == null ? -1 : Math.max(0, (System.currentTimeMillis() - c.syncedAtMillis()) / 1000);
    }

    /**
     * Refresh cycles that did not confirm a snapshot: console unreachable, refused or invalid.
     */
    @Managed
    public long getReloadFailures()
    {
        return reloadFailures.get();
    }

    /**
     * Entries left out of the snapshot in use.
     */
    @Managed
    public long getSnapshotProblems()
    {
        return problemCount.get();
    }

    private boolean isFileMode()
    {
        return "file".equalsIgnoreCase(config.servingSnapshotSource());
    }

    // The cache first: it holds the last snapshot the console gave, which is newer than the seed
    @VisibleForTesting
    void loadLocalCopy()
    {
        if (isFileMode()) {
            loadFile(config.servingSnapshotFallbackFile(), Source.FILE);
            return;
        }
        if (!loadFile(config.servingSnapshotCacheFile(), Source.CACHE)) {
            loadFile(config.servingSnapshotFallbackFile(), Source.SEED);
        }
    }

    private boolean loadFile(String file, Source source)
    {
        if (file == null || file.isBlank() || !Files.isRegularFile(Path.of(file))) {
            return false;
        }
        Path path = Path.of(file);
        try {
            Parsed parsed = ServingSnapshotParser.parse(Files.readString(path, StandardCharsets.UTF_8));
            // A file is as fresh as its last write; a re-read ConfigMap (file mode) is current by definition
            long syncedAt = source == Source.FILE ? System.currentTimeMillis() : Files.getLastModifiedTime(path).toMillis();
            use(parsed, source, syncedAt);
            return true;
        }
        catch (InvalidSnapshotException | IOException e) {
            failed("serving snapshot file " + file + " is not usable: " + e.getMessage());
            return false;
        }
    }

    /**
     * One refresh cycle; never throws, so the schedule cannot stop.
     */
    public void refreshQuietly()
    {
        try {
            if (isFileMode()) {
                loadFile(config.servingSnapshotFallbackFile(), Source.FILE);
            }
            else if (!config.servingSnapshotUrl().isBlank()) {
                refreshFromConsole();
            }
        }
        catch (Throwable t) {
            failed("serving snapshot refresh failed: " + t);
        }
    }

    private void refreshFromConsole()
    {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(config.servingSnapshotUrl()))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        String etag = lastEtag.get();
        if (!etag.isEmpty() && current.get() != null) {
            request.header("If-None-Match", etag);
        }
        // C2: the serving gateway's own token, read on every pull so a rotated Secret takes effect without a restart
        readToken().ifPresent(token -> request.header("Authorization", "Bearer " + token));

        HttpResponse<String> response;
        try {
            response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        catch (IOException e) {
            failed("console unreachable (" + e.getClass().getSimpleName() + ": " + e.getMessage() + "); keeping " + describeCurrent());
            return;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        long now = System.currentTimeMillis();
        if (response.statusCode() == 304) {
            Current c = current.get();
            if (c != null) {
                current.compareAndSet(c, new Current(c.snapshot(), c.source(), now));
                touchCache(now);
                recovered();
            }
            return;
        }
        if (response.statusCode() != 200) {
            failed("console answered HTTP " + response.statusCode() + "; keeping " + describeCurrent());
            return;
        }
        Parsed parsed;
        try {
            parsed = ServingSnapshotParser.parse(response.body());
        }
        catch (InvalidSnapshotException e) {
            // F05: a broken answer is neither used nor written to the cache, and its ETag is not remembered
            failed("console snapshot refused (" + e.getMessage() + "); keeping " + describeCurrent());
            return;
        }
        use(parsed, Source.CONSOLE, now);
        lastEtag.set(response.headers().firstValue("ETag").orElse(""));
        persistCache(response.body());
        recovered();
    }

    private void use(Parsed parsed, Source source, long syncedAtMillis)
    {
        Current previous = current.getAndSet(new Current(parsed.snapshot(), source, syncedAtMillis));
        if (previous == null || !previous.snapshot().version().equals(parsed.snapshot().version()) || previous.source() != source) {
            log.info("Serving snapshot %s in use (from %s)", parsed.snapshot().version(), source);
        }
        problemCount.set(parsed.problems().size());
        Set<String> problems = Set.copyOf(parsed.problems());
        Set<String> reported = reportedProblems.getAndSet(problems);
        // Each left-out entry is logged when it appears, not on every refresh
        problems.stream().filter(p -> !reported.contains(p)).sorted()
                .forEach(p -> log.warn("Serving snapshot %s: left out %s", parsed.snapshot().version(), p));
    }

    private void failed(String message)
    {
        reloadFailures.incrementAndGet();
        // Logged once per distinct failure, so a long console outage does not flood the log
        if (!message.equals(lastFailure.getAndSet(message))) {
            log.warn("%s", message);
        }
    }

    private void recovered()
    {
        if (!lastFailure.getAndSet("").isEmpty()) {
            log.info("Serving snapshot %s confirmed by the console again", getSnapshot().version());
        }
    }

    private String describeCurrent()
    {
        Current c = current.get();
        return c == null ? "no snapshot (not ready)" : "snapshot " + c.snapshot().version() + " from " + c.source();
    }

    private void persistCache(String body)
    {
        String cacheFile = config.servingSnapshotCacheFile();
        if (cacheFile.isBlank()) {
            return;
        }
        try {
            Path target = Path.of(cacheFile);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, body, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (IOException | RuntimeException e) {
            failed("cannot write the serving snapshot cache " + cacheFile + ": " + e.getMessage());
        }
    }

    // An unchanged snapshot (304) is still confirmed: the cache's time is its age after a restart
    private void touchCache(long nowMillis)
    {
        String cacheFile = config.servingSnapshotCacheFile();
        if (cacheFile.isBlank() || !Files.isRegularFile(Path.of(cacheFile))) {
            return;
        }
        try {
            Files.setLastModifiedTime(Path.of(cacheFile), FileTime.fromMillis(nowMillis));
        }
        catch (IOException | RuntimeException e) {
            log.debug(e, "Cannot update the time of %s", cacheFile);
        }
    }

    private Optional<String> readToken()
    {
        String tokenFile = config.servingInternalTokenFile();
        if (tokenFile.isBlank() || !Files.isRegularFile(Path.of(tokenFile))) {
            return Optional.empty();
        }
        try {
            String token = Files.readString(Path.of(tokenFile), StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? Optional.empty() : Optional.of(token);
        }
        catch (IOException e) {
            log.debug(e, "Cannot read %s", tokenFile);
            return Optional.empty();
        }
    }

    private static HttpClient buildHttpClient(Path caBundle)
    {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT);
        if (Files.isRegularFile(caBundle)) {
            try {
                builder.sslContext(trusting(caBundle));
            }
            catch (Exception e) {
                log.warn(e, "Cannot read the CA bundle %s; the console's certificate will not be trusted", caBundle);
            }
        }
        return builder.build();
    }

    /**
     * Trusts every certificate in the bundle, so both roots work while the platform CA rotates (LLD 8.4).
     */
    @VisibleForTesting
    static SSLContext trusting(Path caBundle)
            throws Exception
    {
        Collection<? extends Certificate> certificates;
        try (InputStream in = Files.newInputStream(caBundle)) {
            certificates = CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
        if (certificates.isEmpty()) {
            throw new IOException("no certificate in " + caBundle);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        int i = 0;
        Set<Certificate> seen = new HashSet<>();
        for (Certificate certificate : certificates) {
            if (seen.add(certificate)) {
                trustStore.setCertificateEntry("uqp-ca-" + i++, certificate);
            }
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
