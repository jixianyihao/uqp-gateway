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
import com.auth0.jwt.RegisteredClaims;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.AlgorithmMismatchException;
import com.auth0.jwt.exceptions.IncorrectClaimException;
import com.auth0.jwt.exceptions.JWTDecodeException;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.exceptions.MissingClaimException;
import com.auth0.jwt.exceptions.SignatureVerificationException;
import com.auth0.jwt.exceptions.TokenExpiredException;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auth0.jwt.interfaces.JWTVerifier;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import io.trino.gateway.uqp.spi.UqpSpis.PersonTokenValidation;
import io.trino.gateway.uqp.spi.UqpSpis.TokenAuthenticator;
import jakarta.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

public class UqpAuthService
{
    private static final Logger log = Logger.get(UqpAuthService.class);

    /** The console's own service account, the only caller allowed on the management API (HLD 3.3). */
    public static final String CONSOLE_ACCOUNT = "svc_uqp_console";
    private static final String CONSOLE_ISSUER = "uqp-console";
    private static final String GATEWAY_AUDIENCE = "uqp-gateway";
    private static final long CLOCK_LEEWAY_SECONDS = 30;
    /** Service-account workloads accepted on the analytic entry (LLD 2.2). */
    private static final Set<String> ANALYTIC_SERVICE_WORKLOADS = Set.of("ETL", "AGENT");
    private static final String AUDIT_TOPIC = "uqp-audit-gateway";
    private static final String ADMIN_ONLY_MESSAGE = "管理接口只接受控制台账号 " + CONSOLE_ACCOUNT + " 的 token";

    public static final class AuthFailureException
            extends RuntimeException
    {
        private final int httpStatus;
        private final String reason;
        private final String clientIp;
        private final Map<String, Object> extra;

        public AuthFailureException(int httpStatus, String reason, String message, String clientIp)
        {
            this(httpStatus, reason, message, clientIp, Map.of());
        }

        public AuthFailureException(int httpStatus, String reason, String message, String clientIp, Map<String, Object> extra)
        {
            super(message);
            this.httpStatus = httpStatus;
            this.reason = reason;
            this.clientIp = clientIp;
            Map<String, Object> cleaned = new LinkedHashMap<>();
            if (extra != null) {
                extra.forEach((k, v) -> {
                    if (k != null && v != null) {
                        cleaned.put(k, v);
                    }
                });
            }
            this.extra = Collections.unmodifiableMap(cleaned);
        }

        public int httpStatus()
        {
            return httpStatus;
        }

        public String reason()
        {
            return reason;
        }

        public String clientIp()
        {
            return clientIp;
        }

        public Map<String, Object> extra()
        {
            return extra;
        }

        /**
         * The JSON error answer for this failure; a 401 also carries {@code WWW-Authenticate: Bearer}.
         */
        public Response toResponse()
        {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", reason);
            body.put("message", getMessage());
            body.put("clientIp", clientIp);
            extra.forEach((k, v) -> {
                if (v != null) {
                    body.put(k, v);
                }
            });
            Response.ResponseBuilder builder = Response.status(httpStatus)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(body);
            if (httpStatus == 401) {
                builder.header("WWW-Authenticate", "Bearer");
            }
            return builder.build();
        }
    }

    /** What the caller wants to do: query (and query-side endpoints) or manage the gateway. */
    private enum Purpose
    {
        QUERY,
        ADMIN
    }

    /** A person token's mapping in {@code uqp_token_map}: valid from first verification for the configured TTL. */
    record PersonTokenWindow(String account, Instant firstVerifiedAt, Instant validUntil) {}

    private record ConsoleKeyVerifier(RSAPublicKey publicKey, JWTVerifier verifier) {}

    private record VerifiedServiceJwt(
            String kid,
            RSAPublicKey publicKey,
            DecodedJWT jwt,
            Instant expiresAt,
            @Nullable Instant notBefore,
            @Nullable Instant issuedAt) {}

    private final UqpConfig config;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final UqpServingSnapshotStore servingStore;
    @Nullable
    private final TokenAuthenticator tokenAuthenticator;
    private final AuditPublisher auditPublisher;

    private final AtomicReference<Map<String, ConsoleKeyVerifier>> consoleVerifiers = new AtomicReference<>(Map.of());
    private final Cache<String, VerifiedServiceJwt> verifiedServiceJwtCache;
    private final Cache<String, PersonTokenWindow> personTokenCache;
    private final ScheduledExecutorService keyReloader = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-console-key-reload");
        t.setDaemon(true);
        return t;
    });

    public UqpAuthService(
            UqpConfig config,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable UqpServingSnapshotStore servingStore,
            @Nullable TokenAuthenticator tokenAuthenticator,
            AuditPublisher auditPublisher)
    {
        this.config = requireNonNull(config, "config is null");
        this.analyticStore = analyticStore;
        this.servingStore = servingStore;
        this.tokenAuthenticator = tokenAuthenticator;
        this.auditPublisher = requireNonNull(auditPublisher, "auditPublisher is null");
        this.verifiedServiceJwtCache = Caffeine.newBuilder()
                .maximumSize(config.authCacheSize())
                .expireAfterWrite(Duration.ofMinutes(2))
                .build();
        this.personTokenCache = Caffeine.newBuilder()
                .maximumSize(config.authCacheSize())
                .expireAfterWrite(Duration.ofMinutes(5))
                .build();
        reloadConsoleKeys();
    }

    @PostConstruct
    public void start()
    {
        var _ = keyReloader.scheduleWithFixedDelay(this::reloadConsoleKeys, 30, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop()
    {
        keyReloader.shutdownNow();
    }

    public final void reloadConsoleKeys()
    {
        Map<String, RSAPublicKey> loaded = PemKeyLoader.loadPublicKeys(config.serviceTokenKeyDir());
        if (!loaded.isEmpty()) {
            Map<String, ConsoleKeyVerifier> built = LinkedHashMap.newLinkedHashMap(loaded.size());
            loaded.forEach((kid, key) -> built.put(kid, new ConsoleKeyVerifier(key, buildConsoleVerifier(key))));
            consoleVerifiers.set(Collections.unmodifiableMap(built));
            verifiedServiceJwtCache.invalidateAll();
        }
    }

    private static JWTVerifier buildConsoleVerifier(RSAPublicKey publicKey)
    {
        return JWT.require(Algorithm.RSA256(publicKey, null))
                .withIssuer(CONSOLE_ISSUER)
                .withAudience(GATEWAY_AUDIENCE)
                .withClaimPresence(RegisteredClaims.EXPIRES_AT)
                .withClaimPresence(RegisteredClaims.JWT_ID)
                .acceptLeeway(CLOCK_LEEWAY_SECONDS)
                .build();
    }

    public boolean hasConsolePublicKeys()
    {
        return !consoleVerifiers.get().isEmpty();
    }

    /**
     * The source IP to check: the TCP peer, or the rightmost untrusted IP in the relay's {@code clientIpHeader} when
     * the peer is a trusted proxy. When the peer is a trusted proxy and the header is missing, blank, or malformed,
     * returns an empty address (fail closed; never falls back to the proxy's address).
     */
    public String extractClientIp(HttpServletRequest request)
    {
        String remoteAddr = request.getRemoteAddr();
        if (CidrMatcher.matchesAny(remoteAddr, config.trustedProxyCidrs())) {
            List<String> hops = new ArrayList<>();
            Enumeration<String> headerValues = request.getHeaders(config.clientIpHeader());
            if (headerValues != null && headerValues.hasMoreElements()) {
                while (headerValues.hasMoreElements()) {
                    addCommaSeparated(headerValues.nextElement(), hops);
                }
            }
            else {
                addCommaSeparated(request.getHeader(config.clientIpHeader()), hops);
            }
            if (hops.isEmpty()) {
                return "";
            }
            String lastTrusted = "";
            for (int i = hops.size() - 1; i >= 0; i--) {
                String hop = hops.get(i);
                if (CidrMatcher.parseIp(hop).isEmpty()) {
                    return "";
                }
                if (!CidrMatcher.matchesAny(hop, config.trustedProxyCidrs())) {
                    return hop;
                }
                lastTrusted = hop;
            }
            return lastTrusted;
        }
        return remoteAddr != null ? remoteAddr : "";
    }

    private static void addCommaSeparated(@Nullable String headerValue, List<String> hops)
    {
        if (headerValue == null || headerValue.isBlank()) {
            return;
        }
        for (String part : headerValue.split(",", -1)) {
            hops.add(part.trim());
        }
    }

    /**
     * Authenticates a query-side caller: on analytic a person or an ETL/AGENT service account, on serving a SERVING account.
     */
    public AuthenticatedIdentity authenticateRequest(HttpServletRequest request)
    {
        return authenticate(request, Purpose.QUERY);
    }

    /**
     * Authenticates a management caller: only the console's own service account on the analytic gateway.
     */
    public AuthenticatedIdentity authenticateConsoleAdmin(HttpServletRequest request)
    {
        return authenticate(request, Purpose.ADMIN);
    }

    /**
     * Publishes a REJECTED audit record for an authentication or source failure outside query submission.
     */
    public void publishRejected(HttpServletRequest request, AuthFailureException failure)
    {
        Map<String, Object> record = auditRecord("REJECTED", request);
        record.put("clientIp", failure.clientIp());
        record.put("stage", "SOURCE_NOT_ALLOWED".equals(failure.reason()) ? "SOURCE" : "AUTH");
        record.put("reason", failure.reason());
        record.put("httpStatus", failure.httpStatus());
        auditPublisher.publish(AUDIT_TOPIC, null, record);
    }

    public Map<String, Object> registerPersonToken(HttpServletRequest request)
    {
        if (config.mode() != Mode.ANALYTIC || analyticStore == null || tokenAuthenticator == null) {
            throw new AuthFailureException(403, "WRONG_ENTRY", "只有分析入口可以登记个人 token", extractClientIp(request));
        }
        AuthenticatedIdentity identity = authenticateRequest(request);
        if (identity.accountType() != AccountType.PERSON) {
            throw new AuthFailureException(403, "WRONG_ENTRY", "只能登记个人 token，服务账号 token 不用登记", identity.clientIp());
        }
        String rawToken = request.getHeader("Authorization").substring("Bearer ".length()).trim();
        PersonTokenWindow cached = personTokenCache.getIfPresent(sha256Hex(rawToken));
        Instant validUntil = cached != null ? cached.validUntil() : Instant.now().plus(config.personTokenTtl());
        return Map.of("account", identity.account(), "validUntil", validUntil.toString());
    }

    private AuthenticatedIdentity authenticate(HttpServletRequest request, Purpose purpose)
    {
        String clientIp = extractClientIp(request);
        String rawToken = bearerToken(request, clientIp);
        // Fast path: a cached cryptographically verified service JWT skips Base64/JSON decode and RSA verify;
        // live exp/nbf/iat, active key-id, revocation, account status, and network ACLs are still checked every time.
        DecodedJWT cachedVerified = lookupCachedVerifiedJwt(rawToken);
        DecodedJWT decodedConsoleJwt = cachedVerified != null ? cachedVerified : tryDecodeConsoleJwt(rawToken);
        boolean consoleToken = decodedConsoleJwt != null;
        AuthenticatedIdentity identity;
        if (purpose == Purpose.ADMIN) {
            if (config.mode() != Mode.ANALYTIC) {
                throw new AuthFailureException(403, "WRONG_ENTRY", "网站入口没有管理接口", clientIp);
            }
            if (!consoleToken) {
                throw new AuthFailureException(403, "ADMIN_ONLY", ADMIN_ONLY_MESSAGE, clientIp);
            }
            identity = authenticateServiceJwt(rawToken, decodedConsoleJwt, cachedVerified != null, clientIp);
            if (!CONSOLE_ACCOUNT.equals(identity.account())) {
                throw new AuthFailureException(403, "ADMIN_ONLY", ADMIN_ONLY_MESSAGE, clientIp);
            }
            // The entry's network list is for query callers: narrowing it must not lock the console out of the admin API
            return identity;
        }
        identity = consoleToken
                ? authenticateServiceJwt(rawToken, decodedConsoleJwt, cachedVerified != null, clientIp)
                : authenticatePersonToken(rawToken, clientIp);
        checkQueryWorkload(identity);
        verifySourceNetwork(identity, request);
        return identity;
    }

    private static String bearerToken(HttpServletRequest request, String clientIp)
    {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new AuthFailureException(401, "MISSING_TOKEN", "缺少 Bearer token", clientIp);
        }
        String rawToken = authHeader.substring("Bearer ".length()).trim();
        if (rawToken.isEmpty()) {
            throw new AuthFailureException(401, "MISSING_TOKEN", "Bearer token 是空的", clientIp);
        }
        return rawToken;
    }

    @Nullable
    private DecodedJWT lookupCachedVerifiedJwt(String rawToken)
    {
        VerifiedServiceJwt cached = verifiedServiceJwtCache.getIfPresent(rawToken);
        if (cached == null) {
            return null;
        }
        ConsoleKeyVerifier current = consoleVerifiers.get().get(cached.kid());
        if (current == null || current.publicKey() != cached.publicKey()) {
            verifiedServiceJwtCache.invalidate(rawToken);
            return null;
        }
        // Leave a 2-second margin around leeway boundaries so auth0-jwt produces exact edge errors on expiry/clock skew
        Instant now = Instant.now();
        long safeLeeway = CLOCK_LEEWAY_SECONDS - 2;
        if (cached.expiresAt() == null || !cached.expiresAt().plusSeconds(safeLeeway).isAfter(now)) {
            return null;
        }
        if (cached.notBefore() != null && cached.notBefore().isAfter(now.plusSeconds(safeLeeway))) {
            return null;
        }
        if (cached.issuedAt() != null && cached.issuedAt().isAfter(now.plusSeconds(safeLeeway))) {
            return null;
        }
        return cached.jwt();
    }

    // LLD 2.2: a three-part JWT issued by the console is a service-account token; anything else is a person token
    @Nullable
    private static DecodedJWT tryDecodeConsoleJwt(String rawToken)
    {
        if (!hasExactlyTwoDots(rawToken)) {
            return null;
        }
        try {
            DecodedJWT decoded = JWT.decode(rawToken);
            return CONSOLE_ISSUER.equals(decoded.getIssuer()) ? decoded : null;
        }
        catch (JWTDecodeException _) {
            return null;
        }
    }

    private static boolean hasExactlyTwoDots(String text)
    {
        int first = text.indexOf('.');
        if (first < 0) {
            return false;
        }
        int second = text.indexOf('.', first + 1);
        return second >= 0 && text.indexOf('.', second + 1) < 0;
    }

    private AuthenticatedIdentity authenticateServiceJwt(String rawToken, DecodedJWT decoded, boolean alreadyVerified, String clientIp)
    {
        DecodedJWT verified = alreadyVerified ? decoded : verifyConsoleJwt(rawToken, decoded, clientIp);
        String account = verified.getSubject();
        if (account == null || account.isBlank()) {
            throw new AuthFailureException(401, "BAD_TOKEN", "token 里没有账号（sub）", clientIp);
        }
        String jti = verified.getId();
        if (jti == null || jti.isBlank()) {
            // Without a jti the token could never be revoked on its own
            throw new AuthFailureException(401, "BAD_TOKEN", "token 缺少字段 jti", clientIp);
        }
        if (config.mode() == Mode.SERVING) {
            return servingServiceIdentity(verified, account, jti, clientIp);
        }
        return analyticServiceIdentity(account, jti, clientIp);
    }

    private DecodedJWT verifyConsoleJwt(String rawToken, DecodedJWT decoded, String clientIp)
    {
        String kid = decoded.getKeyId();
        ConsoleKeyVerifier kv = kid != null ? consoleVerifiers.get().get(kid) : null;
        if (kv == null) {
            throw new AuthFailureException(401, "BAD_TOKEN", "不认识 token 的签名密钥：" + kid, clientIp);
        }
        try {
            DecodedJWT verified = kv.verifier().verify(decoded);
            verifiedServiceJwtCache.put(rawToken, new VerifiedServiceJwt(
                    kid,
                    kv.publicKey(),
                    verified,
                    verified.getExpiresAtAsInstant(),
                    verified.getNotBeforeAsInstant(),
                    verified.getIssuedAtAsInstant()));
            return verified;
        }
        catch (TokenExpiredException _) {
            verifiedServiceJwtCache.invalidate(rawToken);
            throw new AuthFailureException(401, "TOKEN_EXPIRED", "服务账号 token 已过期", clientIp);
        }
        catch (MissingClaimException e) {
            throw new AuthFailureException(401, "BAD_TOKEN", "token 缺少字段 " + e.getClaimName(), clientIp);
        }
        catch (IncorrectClaimException e) {
            throw new AuthFailureException(401, "BAD_TOKEN", incorrectClaimMessage(e.getClaimName()), clientIp);
        }
        catch (SignatureVerificationException | AlgorithmMismatchException _) {
            throw new AuthFailureException(401, "BAD_TOKEN", "token 签名校验没通过", clientIp);
        }
        catch (JWTVerificationException _) {
            throw new AuthFailureException(401, "BAD_TOKEN", "token 无效", clientIp);
        }
    }

    private static String incorrectClaimMessage(String claimName)
    {
        return switch (claimName) {
            case "iat", "nbf" -> "token 的签发时间比网关当前时间晚，请检查签发方机器的时钟";
            case "iss" -> "token 不是控制台签发的（iss 不对）";
            case "aud" -> "token 不是发给网关的（aud 不对）";
            default -> "token 字段 " + claimName + " 的值不对";
        };
    }

    private AuthenticatedIdentity servingServiceIdentity(DecodedJWT verified, String account, String jti, String clientIp)
    {
        ServingSnapshot snap = servingStore != null ? servingStore.getSnapshot() : ServingSnapshot.EMPTY;
        if (snap.revokedJtis().contains(jti)) {
            throw new AuthFailureException(401, "REVOKED", "服务账号 token 已被吊销", clientIp);
        }
        // LLD 2.2: the website entry takes only SERVING accounts; the console writes the workload as "workload" and "wl"
        Claim workloadClaim = verified.getClaim("workload");
        Claim wlClaim = verified.getClaim("wl");
        boolean hasWorkload = !workloadClaim.isMissing() && !workloadClaim.isNull();
        boolean hasWl = !wlClaim.isMissing() && !wlClaim.isNull();
        if ((!hasWorkload && !hasWl)
                || (hasWorkload && !"SERVING".equalsIgnoreCase(workloadClaim.asString()))
                || (hasWl && !"SERVING".equalsIgnoreCase(wlClaim.asString()))) {
            throw new AuthFailureException(403, "WRONG_ENTRY", "网站入口只接受负载类型为 SERVING 的服务账号", clientIp);
        }
        // The snapshot lists only ACTIVE SERVING accounts, so a disabled or deleted account stops at once
        ServingAccount registered = snap.serviceAccounts().get(account);
        if (registered == null || !registered.isActiveServing()) {
            throw new AuthFailureException(401, "REVOKED", "服务账号 " + account + " 不是在用的网站账号（没有登记、已停用或已改成其他负载类型）", clientIp);
        }
        String tenant = registered.tenant();
        if (config.isDedicated()) {
            if (!config.ownerTenant().equals(tenant)) {
                throw new AuthFailureException(
                        403,
                        "TENANT_GATEWAY_MISMATCH",
                        "当前为租户 " + config.ownerTenant() + " 的独占在线网关，租户 " + tenant + " 无权访问，请改连对应入口",
                        clientIp,
                        Map.of("ownerTenant", config.ownerTenant(), "tenant", tenant));
            }
        }
        else {
            TenantGatewayMeta dedicated = snap.dedicatedGateways().get(tenant);
            if (dedicated != null) {
                throw new AuthFailureException(
                        403,
                        "USE_DEDICATED_GATEWAY",
                        "租户 " + tenant + " 已启用独占在线网关，请改连 " + dedicated.endpointUrl(),
                        clientIp,
                        Map.of("dedicatedUrl", dedicated.endpointUrl(), "tenant", tenant));
            }
        }
        return new AuthenticatedIdentity(account, AccountType.SERVICE, "SERVING", "standard", jti, clientIp);
    }

    private AuthenticatedIdentity analyticServiceIdentity(String account, String jti, String clientIp)
    {
        AnalyticSnapshot snap = analyticStore != null ? analyticStore.getSnapshot() : AnalyticSnapshot.EMPTY;
        if (snap.revokedJtis().contains(jti)) {
            throw new AuthFailureException(401, "REVOKED", "服务账号 token 已被吊销", clientIp);
        }
        // LLD 2.2: the account must be registered and ACTIVE
        ServiceAccountMeta sa = snap.serviceAccounts().get(account);
        if (sa == null) {
            throw new AuthFailureException(401, "REVOKED", "服务账号 " + account + " 没有登记或已被删除", clientIp);
        }
        if (!sa.active()) {
            throw new AuthFailureException(401, "REVOKED", "服务账号 " + account + " 已停用", clientIp);
        }
        String level = snap.tokenLevelsByJti().getOrDefault(jti, "standard").toLowerCase(Locale.ENGLISH);
        if (!"standard".equals(level) && !"trusted".equals(level)) {
            throw new AuthFailureException(401, "UNKNOWN_LEVEL", "不认识的校验等级：" + level, clientIp);
        }
        return new AuthenticatedIdentity(account, AccountType.SERVICE, sa.workload(), level, jti, clientIp);
    }

    // LLD 2.2: the analytic entry takes ETL and AGENT service accounts; SERVING and CONSOLE accounts have their own entries
    private void checkQueryWorkload(AuthenticatedIdentity identity)
    {
        if (config.mode() == Mode.SERVING || identity.accountType() == AccountType.PERSON) {
            return;
        }
        String workload = identity.workload() == null ? "" : identity.workload();
        if (ANALYTIC_SERVICE_WORKLOADS.contains(workload)) {
            return;
        }
        String message = switch (workload) {
            case "SERVING" -> "网站用的服务账号请走网站入口";
            case "CONSOLE" -> "控制台账号只能调用管理接口";
            default -> "负载类型为 " + workload + " 的服务账号不能用分析入口，只接受 ETL 或 AGENT";
        };
        throw new AuthFailureException(403, "WRONG_ENTRY", message, identity.clientIp());
    }

    private AuthenticatedIdentity authenticatePersonToken(String rawToken, String clientIp)
    {
        if (config.mode() == Mode.SERVING) {
            throw new AuthFailureException(403, "WRONG_ENTRY", "网站入口只接受 SERVING 服务账号的 JWT", clientIp);
        }
        if (analyticStore == null || tokenAuthenticator == null) {
            throw new AuthFailureException(503, "IDENTITY_UNAVAILABLE", "身份服务暂时不可用", clientIp);
        }

        String tokenHash = sha256Hex(rawToken);
        PersonTokenWindow mapped = personTokenCache.getIfPresent(tokenHash);
        if (mapped == null) {
            mapped = lookupPersonTokenDb(tokenHash, clientIp).orElse(null);
        }
        if (mapped == null) {
            PersonTokenValidation val;
            try {
                val = tokenAuthenticator.validatePersonToken(rawToken);
            }
            catch (IOException e) {
                log.warn(e, "SSO introspection failed");
                throw new AuthFailureException(503, "IDENTITY_UNAVAILABLE", "统一登录暂时不可用", clientIp);
            }
            if (!val.active() || val.account() == null || val.account().isBlank()) {
                throw new AuthFailureException(401, "BAD_TOKEN", "统一登录 token 无效或已过期", clientIp);
            }
            if (val.expiresAt() != null && !val.expiresAt().isAfter(Instant.now())) {
                throw new AuthFailureException(401, "TOKEN_EXPIRED", "统一登录 token 已过期，请重新获取", clientIp);
            }
            mapped = upsertPersonTokenDb(tokenHash, val.account(), val.expiresAt(), clientIp);
        }
        personTokenCache.put(tokenHash, mapped);

        if (Instant.now().isAfter(mapped.validUntil())) {
            throw new AuthFailureException(401, "TOKEN_EXPIRED", "这个 token 在网关的有效期已过，请重新获取", clientIp);
        }
        Instant revokedBefore = analyticStore.getSnapshot().personRevokedBefore().get(mapped.account());
        if (revokedBefore != null && !mapped.firstVerifiedAt().isAfter(revokedBefore)) {
            throw new AuthFailureException(401, "REVOKED", "个人 token 已被吊销", clientIp);
        }
        return new AuthenticatedIdentity(mapped.account(), AccountType.PERSON, "ADHOC", "standard", "", clientIp);
    }

    private Optional<PersonTokenWindow> lookupPersonTokenDb(String tokenHash, String clientIp)
    {
        try {
            return analyticStore.getJdbi().withHandle(h ->
                    h.createQuery("SELECT account, first_verified_at, valid_until FROM uqp_token_map WHERE token_hash = :h")
                            .bind("h", tokenHash)
                            .map((rs, _) -> readPersonTokenWindow(rs))
                            .findOne());
        }
        catch (Exception e) {
            log.warn(e, "Failed querying uqp_token_map");
            throw new AuthFailureException(503, "IDENTITY_UNAVAILABLE", "个人 token 映射表暂时不可用", clientIp);
        }
    }

    private PersonTokenWindow upsertPersonTokenDb(String tokenHash, String account, @Nullable Instant tokenExpiresAt, String clientIp)
    {
        if (tokenExpiresAt != null && !tokenExpiresAt.isAfter(Instant.now())) {
            throw new AuthFailureException(401, "TOKEN_EXPIRED", "统一登录 token 已过期，请重新获取", clientIp);
        }
        long ttlSec = config.personTokenTtl().toSeconds();
        try {
            return analyticStore.getJdbi().withHandle(h -> {
                if (tokenExpiresAt != null) {
                    h.createUpdate("INSERT INTO uqp_token_map(token_hash, account, first_verified_at, valid_until) "
                                    + "VALUES (:h, :a, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', "
                                    + "LEAST((CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + (:ttl * INTERVAL '1 second'), :tokenExp)) "
                                    + "ON CONFLICT (token_hash) DO NOTHING")
                            .bind("h", tokenHash)
                            .bind("a", account)
                            .bind("ttl", ttlSec)
                            .bind("tokenExp", LocalDateTime.ofInstant(tokenExpiresAt, ZoneOffset.UTC))
                            .execute();
                }
                else {
                    h.createUpdate("INSERT INTO uqp_token_map(token_hash, account, first_verified_at, valid_until) "
                                    + "VALUES (:h, :a, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC', "
                                    + "(CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + (:ttl * INTERVAL '1 second')) "
                                    + "ON CONFLICT (token_hash) DO NOTHING")
                            .bind("h", tokenHash)
                            .bind("a", account)
                            .bind("ttl", ttlSec)
                            .execute();
                }
                return h.createQuery("SELECT account, first_verified_at, valid_until FROM uqp_token_map WHERE token_hash = :h")
                        .bind("h", tokenHash)
                        .map((rs, _) -> readPersonTokenWindow(rs))
                        .one();
            });
        }
        catch (Exception e) {
            log.warn(e, "Failed upserting uqp_token_map");
            throw new AuthFailureException(503, "IDENTITY_UNAVAILABLE", "个人 token 映射表暂时写不进去", clientIp);
        }
    }

    // The TIMESTAMP(3) columns hold UTC wall-clock time, so read them without the JVM zone
    static PersonTokenWindow readPersonTokenWindow(ResultSet rs)
            throws SQLException
    {
        return new PersonTokenWindow(
                rs.getString("account"),
                utcInstant(rs, "first_verified_at"),
                utcInstant(rs, "valid_until"));
    }

    private static Instant utcInstant(ResultSet rs, String column)
            throws SQLException
    {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        if (value == null) {
            throw new SQLException("uqp_token_map." + column + " is null");
        }
        return value.toInstant(ZoneOffset.UTC);
    }

    private void verifySourceNetwork(AuthenticatedIdentity identity, HttpServletRequest request)
    {
        if ("trusted".equalsIgnoreCase(identity.level())) {
            // HLD 3.4: trusted tokens skip the network check, and every use is audited
            publishTrustedAccess(identity, request);
            return;
        }
        List<String> allowed = config.mode() == Mode.SERVING
                ? (servingStore != null ? servingStore.getSnapshot().allowedNetworks() : List.of())
                : (analyticStore != null ? analyticStore.getSnapshot().allowedNetworksAnalytic() : List.of());
        // No implicit allow-all: an empty list admits nobody, so 0.0.0.0/0 must be listed to open an entry
        if (!CidrMatcher.matchesAny(identity.clientIp(), allowed)) {
            throw new AuthFailureException(403, "SOURCE_NOT_ALLOWED", "来源 IP 不在这个入口允许的网段内：" + identity.clientIp(), identity.clientIp());
        }
    }

    private void publishTrustedAccess(AuthenticatedIdentity identity, HttpServletRequest request)
    {
        Map<String, Object> record = auditRecord("TRUSTED_ACCESS", request);
        record.put("account", identity.account());
        record.put("accountType", identity.accountType().name());
        record.put("workload", identity.workload());
        record.put("level", identity.level());
        record.put("jti", identity.jti());
        record.put("clientIp", identity.clientIp());
        auditPublisher.publish(AUDIT_TOPIC, null, record);
    }

    private Map<String, Object> auditRecord(String recordType, HttpServletRequest request)
    {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("recordType", recordType);
        record.put("recordId", UUID.randomUUID().toString());
        record.put("recordTime", Instant.now().toEpochMilli());
        record.put("entry", config.mode().name().toLowerCase(Locale.ENGLISH));
        record.put("gatewayInstance", config.gatewayInstanceId());
        record.put("method", request.getMethod());
        record.put("path", request.getRequestURI());
        return record;
    }

    private static String sha256Hex(String text)
    {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
