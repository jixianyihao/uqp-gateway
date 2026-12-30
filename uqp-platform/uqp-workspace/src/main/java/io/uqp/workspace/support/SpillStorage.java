package io.uqp.workspace.support;

import io.uqp.workspace.WorkspaceConfig.SpillConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Pluggable spill storage for audited query result exports across multi-replica {@code uqp-workspace} pods.
 * Supports local disk (+ Redis cross-pod mirror up to 4 MiB) and S3/MinIO-compatible object storage (AWS SigV4).
 */
public interface SpillStorage
{
    int REDIS_MIRROR_MAX_BYTES = 4 * 1024 * 1024;
    long REDIS_MIRROR_TTL_SEC = 1800L;

    void put(String execId, byte[] jsonlBytes) throws IOException;

    Optional<byte[]> get(String execId) throws IOException;

    boolean exists(String execId);

    void delete(String execId);

    static SpillStorage create(SpillConfig config, UnifiedJedis redis, HttpClient http)
    {
        if (config != null && config.isS3()) {
            return new S3SpillStorage(config, http);
        }
        Path dir = (config != null && config.localDir() != null) ? config.localDir() : Path.of("/tmp/ws-results");
        return new LocalSpillStorage(dir, redis);
    }

    final class LocalSpillStorage
            implements SpillStorage
    {
        private static final Logger log = LoggerFactory.getLogger(LocalSpillStorage.class);
        private static final String REDIS_SPILL_PREFIX = "ws:spill:";

        private final Path dir;
        private final UnifiedJedis redis;

        public LocalSpillStorage(Path dir, UnifiedJedis redis)
        {
            this.dir = dir;
            this.redis = redis;
            try {
                Files.createDirectories(dir);
            }
            catch (IOException e) {
                log.warn("Could not create spill directory {}: {}", dir, e.getMessage());
            }
        }

        private Path spillPath(String execId)
        {
            if (execId == null || !execId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid execution id for spill storage");
            }
            return dir.resolve(execId + ".jsonl").normalize();
        }

        @Override
        public void put(String execId, byte[] jsonlBytes)
                throws IOException
        {
            Path path = spillPath(execId);
            Files.write(path, jsonlBytes);
            if (redis != null && jsonlBytes.length > 0 && jsonlBytes.length <= REDIS_MIRROR_MAX_BYTES) {
                try {
                    redis.setex(REDIS_SPILL_PREFIX + execId, REDIS_MIRROR_TTL_SEC, Base64.getEncoder().encodeToString(jsonlBytes));
                }
                catch (RuntimeException e) {
                    log.debug("Redis spill mirror skipped for {}: {}", execId, e.getMessage());
                }
            }
        }

        @Override
        public Optional<byte[]> get(String execId)
                throws IOException
        {
            Path path = spillPath(execId);
            if (Files.isRegularFile(path)) {
                return Optional.of(Files.readAllBytes(path));
            }
            if (redis != null) {
                try {
                    String b64 = redis.get(REDIS_SPILL_PREFIX + execId);
                    if (b64 != null && !b64.isBlank()) {
                        return Optional.of(Base64.getDecoder().decode(b64));
                    }
                }
                catch (RuntimeException e) {
                    log.debug("Redis spill lookup failed for {}: {}", execId, e.getMessage());
                }
            }
            return Optional.empty();
        }

        @Override
        public boolean exists(String execId)
        {
            if (execId == null || !execId.matches("[A-Za-z0-9_-]{1,64}")) {
                return false;
            }
            if (Files.isRegularFile(spillPath(execId))) {
                return true;
            }
            if (redis != null) {
                try {
                    return Boolean.TRUE.equals(redis.exists(REDIS_SPILL_PREFIX + execId));
                }
                catch (RuntimeException ignored) {
                }
            }
            return false;
        }

        @Override
        public void delete(String execId)
        {
            if (execId == null || !execId.matches("[A-Za-z0-9_-]{1,64}")) {
                return;
            }
            try {
                Files.deleteIfExists(spillPath(execId));
            }
            catch (IOException ignored) {
            }
            if (redis != null) {
                try {
                    redis.del(REDIS_SPILL_PREFIX + execId);
                }
                catch (RuntimeException ignored) {
                }
            }
        }
    }

    /**
     * Lightweight S3 / MinIO-compatible SigV4 HTTP object storage implementation (zero heavy AWS SDK dependency).
     */
    final class S3SpillStorage
            implements SpillStorage
    {
        private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
        private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd");
        private static final Duration TIMEOUT = Duration.ofSeconds(20);

        private final SpillConfig config;
        private final HttpClient http;

        public S3SpillStorage(SpillConfig config, HttpClient http)
        {
            this.config = config;
            this.http = http;
        }

        @Override
        public void put(String execId, byte[] jsonlBytes)
                throws IOException
        {
            HttpResponse<byte[]> resp = signedSend("PUT", objectPath(execId), jsonlBytes);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("S3 PUT failed with HTTP " + resp.statusCode());
            }
        }

        @Override
        public Optional<byte[]> get(String execId)
                throws IOException
        {
            HttpResponse<byte[]> resp = signedSend("GET", objectPath(execId), new byte[0]);
            if (resp.statusCode() == 404) {
                return Optional.empty();
            }
            if (resp.statusCode() != 200) {
                throw new IOException("S3 GET failed with HTTP " + resp.statusCode());
            }
            return Optional.of(resp.body());
        }

        @Override
        public boolean exists(String execId)
        {
            try {
                return signedSend("HEAD", objectPath(execId), new byte[0]).statusCode() == 200;
            }
            catch (IOException e) {
                return false;
            }
        }

        @Override
        public void delete(String execId)
        {
            try {
                signedSend("DELETE", objectPath(execId), new byte[0]);
            }
            catch (IOException ignored) {
            }
        }

        private String objectPath(String execId)
        {
            if (execId == null || !execId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid execution id for S3 spill storage");
            }
            String prefix = (config.s3Prefix() == null ? "" : config.s3Prefix()).replaceAll("^/+|/+$", "");
            return "/" + config.s3Bucket() + "/" + (prefix.isEmpty() ? "" : prefix + "/") + execId + ".jsonl";
        }

        private HttpResponse<byte[]> signedSend(String method, String canonicalPath, byte[] body)
                throws IOException
        {
            URI uri = URI.create(config.s3Endpoint() + canonicalPath);
            ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
            String amzDate = AMZ_DATE.format(now);
            String dateStamp = DATE_STAMP.format(now);
            String payloadHash = sha256Hex(body);
            String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
            String region = (config.s3Region() == null || config.s3Region().isBlank()) ? "us-east-1" : config.s3Region();
            String rawPath = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();

            String canonicalHeaders = "host:" + host + "\nx-amz-content-sha256:" + payloadHash + "\nx-amz-date:" + amzDate + "\n";
            String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
            String canonicalRequest = method + "\n" + rawPath + "\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
            String credentialScope = dateStamp + "/" + region + "/s3/aws4_request";
            String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + credentialScope + "\n" + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            byte[] signingKey = sigV4Key(config.s3SecretKey(), dateStamp, region);
            String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));
            String auth = "AWS4-HMAC-SHA256 Credential=" + config.s3AccessKey() + "/" + credentialScope
                    + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(TIMEOUT)
                    .header("x-amz-date", amzDate)
                    .header("x-amz-content-sha256", payloadHash)
                    .header("Authorization", auth);
            if ("PUT".equals(method)) {
                req.PUT(HttpRequest.BodyPublishers.ofByteArray(body));
            }
            else {
                req.method(method, HttpRequest.BodyPublishers.noBody());
            }
            try {
                return http.send(req.build(), HttpResponse.BodyHandlers.limiting(
                        HttpResponse.BodyHandlers.ofByteArray(), 64L * 1024 * 1024));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("S3 request interrupted", e);
            }
        }

        private static byte[] sigV4Key(String secret, String dateStamp, String region)
        {
            byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
            byte[] kRegion = hmacSha256(kDate, region);
            byte[] kService = hmacSha256(kRegion, "s3");
            return hmacSha256(kService, "aws4_request");
        }

        private static byte[] hmacSha256(byte[] key, String data)
        {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            }
            catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private static String sha256Hex(byte[] bytes)
        {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            }
            catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
