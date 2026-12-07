package io.uqp.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Independent copies of terminal Adapter resource metrics. The landing service acknowledges durable writes. */
final class UsageReceiptPublisher
{
    private static final Logger log = LoggerFactory.getLogger(UsageReceiptPublisher.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> FIELDS = List.of("recordType", "queryId", "engine", "state", "usage",
            "workload", "tenant", "cid", "account", "resourceGroup", "sparkPool", "endTime", "usageMs",
            "rows", "bytes", "elapsedMs", "queuedMs", "sparkScanOutputRows", "sparkScanFileBytes",
            "sparkObservedStageInputBytes", "backendQueryId", "jdbcTraceId");
    static final String LOG_PREFIX = "UQP_USAGE_RECEIPT ";

    private final boolean logEnabled;
    private final URI endpoint;
    private final Path tokenFile;
    private final AtomicReference<String> lastValidToken;
    private final HttpClient http;
    private final ThreadPoolExecutor workers;
    private final AtomicLong failures = new AtomicLong();

    private UsageReceiptPublisher(boolean logEnabled, URI endpoint, Path tokenFile, String initialToken, HttpClient http)
    {
        this.logEnabled = logEnabled;
        this.endpoint = endpoint;
        this.tokenFile = tokenFile;
        this.lastValidToken = new AtomicReference<>(initialToken);
        this.http = http;
        this.workers = http == null ? null : new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(512), Thread.ofPlatform().daemon(true).name("uqp-usage-receipt-", 0).factory());
    }

    static UsageReceiptPublisher disabled()
    {
        return new UsageReceiptPublisher(false, null, null, null, null);
    }

    static UsageReceiptPublisher configure(boolean logEnabled, String url, String tokenPath, String caPath)
            throws IOException
    {
        if (url.isBlank()) {
            return new UsageReceiptPublisher(logEnabled, null, null, null, null);
        }
        URI endpoint = URI.create(url);
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("UQP_USAGE_RECEIPT_URL requires an HTTPS origin and path without credentials, query or fragment");
        }
        if (tokenPath.isBlank()) {
            throw new IllegalArgumentException("UQP_USAGE_RECEIPT_TOKEN_FILE is required with UQP_USAGE_RECEIPT_URL");
        }
        Path tokenFile = Path.of(tokenPath);
        String initialToken = readToken(tokenFile);
        HttpClient.Builder client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3));
        if (!caPath.isBlank()) {
            try {
                client.sslContext(ConnectionCache.trusting(Path.of(caPath)));
            }
            catch (GeneralSecurityException e) {
                throw new IOException("Invalid usage receipt CA bundle", e);
            }
        }
        return new UsageReceiptPublisher(logEnabled, endpoint, tokenFile, initialToken, client.build());
    }

    private String resolveToken()
            throws IOException
    {
        try {
            String current = readToken(tokenFile);
            lastValidToken.set(current);
            return current;
        }
        catch (IOException | RuntimeException e) {
            String fallback = lastValidToken.get();
            if (fallback != null && !fallback.isEmpty()) {
                log.warn("Cannot re-read usage receipt token file {}; using last valid token: {}", tokenFile, e.toString());
                return fallback;
            }
            if (e instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("Cannot read usage receipt token file", e);
        }
    }

    private static String readToken(Path path) throws IOException
    {
        String token = Files.readString(path, StandardCharsets.UTF_8).trim();
        if (token.isEmpty() || token.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid usage receipt token file");
        }
        return token;
    }

    void capture(Map<String, Object> completion)
    {
        if ((!logEnabled && workers == null) || !"COMPLETED".equals(completion.get("recordType"))) {
            return;
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String field : FIELDS) {
            if (completion.get(field) != null) {
                fields.put(field, completion.get(field));
            }
        }
        try {
            String receipt = JSON.writeValueAsString(fields);
            if (logEnabled) {
                System.out.println(LOG_PREFIX + receipt);
            }
            if (workers != null) {
                workers.execute(() -> deliver(receipt));
            }
        }
        catch (JsonProcessingException | RejectedExecutionException e) {
            failed(1, e.getClass().getSimpleName());
        }
    }

    private void deliver(String receipt)
    {
        String reason = "no acknowledgement";
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + resolveToken())
                            .POST(HttpRequest.BodyPublishers.ofString(receipt, StandardCharsets.UTF_8)).build();
                    var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
                    // The acknowledgement is in the headers. A stalled error response body must not occupy this worker.
                    response.body().close();
                    int status = response.statusCode();
                    if (status == 204) {
                        return;
                    }
                    reason = "HTTP " + status;
                    if (status < 500 && status != 429 && status != 408) {
                        break;
                    }
                }
                catch (IOException e) {
                    reason = e.getClass().getSimpleName();
                }
                if (attempt < 3) {
                    Thread.sleep(200L * attempt);
                }
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reason = "interrupted";
        }
        catch (RuntimeException e) {
            reason = e.getClass().getSimpleName();
        }
        failed(1, reason);
    }

    long failures()
    {
        return failures.get();
    }

    private void failed(int count, String reason)
    {
        long total = failures.addAndGet(count);
        if (total == count || total / 100 > (total - count) / 100) {
            log.warn("Usage receipts without durable acknowledgement: {} ({})", total, reason);
        }
    }

    void close(long timeoutMs)
    {
        if (workers == null) {
            return;
        }
        workers.shutdown();
        try {
            if (workers.awaitTermination(Math.max(0, timeoutMs), TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        finally {
            int abandoned = workers.shutdownNow().size();
            if (abandoned > 0) {
                failed(abandoned, "shutdown before delivery");
            }
            http.shutdownNow();
        }
    }
}
