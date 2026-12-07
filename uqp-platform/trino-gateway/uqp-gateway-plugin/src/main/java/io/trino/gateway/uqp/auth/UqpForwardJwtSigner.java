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
package io.trino.gateway.uqp.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.airlift.log.Logger;
import io.trino.gateway.ha.handler.HeaderOverrideRequestWrapper;
import io.trino.gateway.ha.security.ProxyRequestAuthenticator;
import io.trino.gateway.uqp.config.UqpConfig;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.interfaces.RSAPrivateKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * Signs short-lived (5m) RS256 forwarding JWTs for backend Trino and Adapter requests.
 * Replaces client Authorization headers so backends trust only the gateway.
 */
public class UqpForwardJwtSigner
        implements ProxyRequestAuthenticator
{
    public static final String ATTR_VERIFIED_ACCOUNT = "uqp.verifiedAccount";
    /** The gateway's fixed backend identity for paging, cancel and heartbeat (HLD 3.2). */
    public static final String INTERNAL_SUBJECT = "uqp-gateway";

    private static final Logger log = Logger.get(UqpForwardJwtSigner.class);
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(5);
    // A signed token is reused for 1 minute, so every token handed out still has at least 4 minutes left
    private static final Duration TOKEN_REUSE = Duration.ofMinutes(1);
    private static final long KEY_RETRY_NANOS = Duration.ofSeconds(10).toNanos();
    private static final String STATEMENT_PREFIX = "/v1/statement/";
    private static final String QUEUED_PREFIX = "queued/";
    private static final String EXECUTING_PREFIX = "executing/";
    private static final String PARTIAL_CANCEL_PREFIX = "partialCancel/";
    private static final Set<String> PAGING_METHODS = Set.of("GET", "HEAD", "DELETE");
    // The client's own identity and privilege headers never reach a backend: the forwarding JWT's subject is the only
    // identity, sent as both X-Trino-User and X-Trino-Original-User. trino-cli sends X-Trino-Original-User with its
    // local user name, which Trino would otherwise read as that user impersonating the account.
    private static final Set<String> REMOVED_HEADERS = Set.of(
            "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "X-Forwarded-Port", "Forwarded",
            "X-Trino-Original-Roles",
            "X-Trino-Path",
            "X-Trino-Role",
            "X-Trino-Extra-Credential",
            "X-Trino-Prepared-Statement",
            "X-Trino-Transaction-Id",
            "X-Trino-Resource-Estimate");
    private static final Set<String> HEADERS_REMOVED_WITHOUT_CREDENTIAL = Set.of(
            "Authorization", "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host", "X-Forwarded-Port", "Forwarded",
            "X-Trino-Original-Roles",
            "X-Trino-Path",
            "X-Trino-Role",
            "X-Trino-Extra-Credential",
            "X-Trino-Prepared-Statement",
            "X-Trino-Transaction-Id",
            "X-Trino-Resource-Estimate");

    private final UqpConfig config;
    private final String activeKid;
    private final Cache<String, String> tokensBySubject = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(TOKEN_REUSE)
            .build();
    private volatile RSAPrivateKey privateKey;
    private volatile long nextKeyRetryNanos = System.nanoTime();

    public UqpForwardJwtSigner(UqpConfig config)
    {
        this.config = requireNonNull(config, "config is null");
        this.activeKid = config.forwardSignActiveKid();
        reloadKey();
    }

    public final synchronized void reloadKey()
    {
        Path keyFile = Path.of(config.forwardSignKeyDir(), activeKid + ".key");
        if (!Files.isRegularFile(keyFile)) {
            log.warn("Forward signing key not found at %s", keyFile);
            return;
        }
        try {
            this.privateKey = PemKeyLoader.readRsaPrivateKey(keyFile);
            tokensBySubject.invalidateAll();
        }
        catch (Exception e) {
            log.error(e, "Failed loading forward signing key %s", keyFile);
        }
    }

    public boolean isReady()
    {
        return privateKey != null;
    }

    /**
     * A forwarding JWT for the subject. One RSA signature per subject per minute instead of one per request,
     * since paging (always the internal subject) is the bulk of proxied requests.
     */
    public String signForSubject(String subject)
    {
        RSAPrivateKey key = loadedKey();
        return tokensBySubject.get(subject, s -> sign(s, key));
    }

    @Override
    public HttpServletRequest authenticate(HttpServletRequest request)
    {
        String subject = backendSubject(request);
        if (subject == null) {
            // Version probe: Trino serves /v1/info without authentication, so forward no credential at all
            return new HeaderOverrideRequestWrapper(request, Map.of(), HEADERS_REMOVED_WITHOUT_CREDENTIAL);
        }
        return new HeaderOverrideRequestWrapper(
                request,
                Map.of(
                        "Authorization", "Bearer " + signForSubject(subject),
                        "X-Trino-User", subject,
                        "X-Trino-Original-User", subject),
                REMOVED_HEADERS);
    }

    /**
     * GET, HEAD (heartbeat) or DELETE on a Trino paging, cancel or heartbeat URI.
     */
    public static boolean isPagingRequest(String method, String path)
    {
        return extractPagingQueryId(method, path) != null;
    }

    /**
     * Single-pass validator and extractor for Trino/Adapter paging, cancel, and heartbeat URIs:
     * {@code /v1/statement/{queued|executing}/<queryId>/<slug>/<token>} and
     * {@code /v1/statement/executing/partialCancel/<queryId>/<stage>/<slug>/<token>}.
     * Returns the validated query id, or {@code null} if the method or path does not match.
     */
    @Nullable
    public static String extractPagingQueryId(@Nullable String method, @Nullable String path)
    {
        if (method == null || path == null || !PAGING_METHODS.contains(method) || !path.startsWith(STATEMENT_PREFIX)) {
            return null;
        }
        int len = path.length();
        int i = STATEMENT_PREFIX.length();
        boolean partialCancel = false;
        if (path.startsWith(EXECUTING_PREFIX, i)) {
            i += EXECUTING_PREFIX.length();
            if (path.startsWith(PARTIAL_CANCEL_PREFIX, i)) {
                i += PARTIAL_CANCEL_PREFIX.length();
                partialCancel = true;
            }
        }
        else if (path.startsWith(QUEUED_PREFIX, i)) {
            i += QUEUED_PREFIX.length();
        }
        else {
            return null;
        }

        // <queryId> = [0-9]+_[0-9]+_[0-9]+_[a-z0-9]+
        int qidStart = i;
        i = scanDigits(path, i, len);
        if (i < 0 || i >= len || path.charAt(i) != '_') {
            return null;
        }
        i = scanDigits(path, i + 1, len);
        if (i < 0 || i >= len || path.charAt(i) != '_') {
            return null;
        }
        i = scanDigits(path, i + 1, len);
        if (i < 0 || i >= len || path.charAt(i) != '_') {
            return null;
        }
        i = scanLowerAlnum(path, i + 1, len);
        if (i < 0 || i >= len || path.charAt(i) != '/') {
            return null;
        }
        int qidEnd = i;
        i++;

        // optional <stage> = [0-9]+ for partialCancel
        if (partialCancel) {
            i = scanDigits(path, i, len);
            if (i < 0 || i >= len || path.charAt(i) != '/') {
                return null;
            }
            i++;
        }

        // <slug> = [A-Za-z0-9_]+
        int slugStart = i;
        while (i < len) {
            char c = path.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                i++;
            }
            else {
                break;
            }
        }
        if (i == slugStart || i >= len || path.charAt(i) != '/') {
            return null;
        }
        i++;

        // <token> = [0-9]+ at end of path
        int tokenEnd = scanDigits(path, i, len);
        if (tokenEnd != len) {
            return null;
        }
        return path.substring(qidStart, qidEnd);
    }

    private static int scanDigits(String s, int start, int len)
    {
        int i = start;
        while (i < len) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                i++;
            }
            else {
                break;
            }
        }
        return i > start ? i : -1;
    }

    private static int scanLowerAlnum(String s, int start, int len)
    {
        int i = start;
        while (i < len) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                i++;
            }
            else {
                break;
            }
        }
        return i > start ? i : -1;
    }

    /**
     * The backend identity of a proxied request, or null for the unauthenticated version probe.
     * Only a submission that the interceptor authenticated carries a user; only paging gets the internal identity.
     */
    static String backendSubject(HttpServletRequest request)
    {
        if (request.getAttribute(ATTR_VERIFIED_ACCOUNT) instanceof String account && !account.isBlank()) {
            return account;
        }
        String method = request.getMethod();
        String path = request.getRequestURI();
        if (isPagingRequest(method, path)) {
            return INTERNAL_SUBJECT;
        }
        if ("GET".equals(method) && "/v1/info".equals(path)) {
            return null;
        }
        // Never hand a backend credential to a request that skipped authentication and governance
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "PATH_DENIED");
        body.put("message", "这个请求没有经过网关认证，不能转发到后端：" + method + " " + path);
        throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(body)
                .build());
    }

    private RSAPrivateKey loadedKey()
    {
        RSAPrivateKey key = privateKey;
        if (key == null && System.nanoTime() - nextKeyRetryNanos >= 0) {
            // Retry a missing key at most every 10 seconds, so a missing file does not cost a read and a warning per request
            nextKeyRetryNanos = System.nanoTime() + KEY_RETRY_NANOS;
            reloadKey();
            key = privateKey;
        }
        if (key == null) {
            throw new IllegalStateException("Forward signing private key is not loaded");
        }
        return key;
    }

    private String sign(String subject, RSAPrivateKey key)
    {
        Instant now = Instant.now();
        return JWT.create()
                .withKeyId(activeKid)
                .withIssuer("uqp-gateway")
                .withAudience("uqp-backend")
                .withSubject(subject)
                .withJWTId(UUID.randomUUID().toString())
                .withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(now.plus(TOKEN_LIFETIME)))
                .sign(Algorithm.RSA256(null, key));
    }
}
