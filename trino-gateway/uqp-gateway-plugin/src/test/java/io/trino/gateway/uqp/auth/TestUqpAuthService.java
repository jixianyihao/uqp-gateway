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
import io.trino.gateway.uqp.UqpTestSupport.RecordingAuditPublisher;
import io.trino.gateway.uqp.UqpTestSupport.TestingKeys;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpAuthService.PersonTokenWindow;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.AuthenticatedIdentity;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.spi.UqpSpis.PersonTokenValidation;
import io.trino.gateway.uqp.spi.UqpSpis.TokenAuthenticator;
import jakarta.servlet.http.HttpServletRequest;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.HandleCallback;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.result.ResultIterable;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.statement.Update;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.trino.gateway.uqp.UqpTestSupport.CONSOLE_KID;
import static io.trino.gateway.uqp.UqpTestSupport.analyticSnapshot;
import static io.trino.gateway.uqp.UqpTestSupport.bearer;
import static io.trino.gateway.uqp.UqpTestSupport.createKeys;
import static io.trino.gateway.uqp.UqpTestSupport.request;
import static io.trino.gateway.uqp.UqpTestSupport.rsaKeyPair;
import static io.trino.gateway.uqp.UqpTestSupport.serviceAccount;
import static io.trino.gateway.uqp.UqpTestSupport.writePkcs1Pem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestUqpAuthService
{
    private static final String CLIENT_IP = "10.244.1.5";
    private static final List<String> ALLOWED = List.of("10.244.0.0/16");

    @TempDir
    static Path tempDir;
    private static TestingKeys keys;

    private RecordingAuditPublisher audit;
    private AtomicInteger ssoCalls;

    @BeforeAll
    static void createKeyFiles()
            throws Exception
    {
        keys = createKeys(tempDir);
    }

    @BeforeEach
    void resetRecorders()
    {
        audit = new RecordingAuditPublisher();
        ssoCalls = new AtomicInteger();
    }

    @Test
    void acceptsEtlAndAgentServiceAccounts()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        AuthenticatedIdentity etl = auth.authenticateRequest(query(token("svc_etl")));
        assertThat(etl.account()).isEqualTo("svc_etl");
        assertThat(etl.accountType()).isEqualTo(AccountType.SERVICE);
        assertThat(etl.workload()).isEqualTo("ETL");
        assertThat(etl.level()).isEqualTo("standard");
        assertThat(etl.clientIp()).isEqualTo(CLIENT_IP);

        assertThat(auth.authenticateRequest(query(token("svc_agent"))).workload()).isEqualTo("AGENT");
    }

    @Test
    void rejectsUnregisteredAndDisabledServiceAccounts()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        // An offboarded account whose row was deleted must not fall back to ETL
        assertFailure(() -> auth.authenticateRequest(query(token("svc_deleted"))), 401, "REVOKED");
        assertFailure(() -> auth.authenticateRequest(query(token("svc_disabled"))), 401, "REVOKED");
        // An empty snapshot (for example a missing table) accepts no service account at all
        UqpAuthService empty = analytic(analyticSnapshot(Map.of(), Set.of(), Map.of(), Map.of(), ALLOWED));
        assertFailure(() -> empty.authenticateRequest(query(token("svc_etl"))), 401, "REVOKED");
    }

    @Test
    void analyticEntryRejectsOtherWorkloads()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        assertFailure(() -> auth.authenticateRequest(query(token("svc_web"))), 403, "WRONG_ENTRY");
        assertFailure(() -> auth.authenticateRequest(query(token("svc_uqp_console"))), 403, "WRONG_ENTRY");
        assertFailure(() -> auth.authenticateRequest(query(token("svc_adhoc"))), 403, "WRONG_ENTRY");
    }

    @Test
    void managementOnlyForTheConsoleAccount()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        AuthenticatedIdentity console = auth.authenticateConsoleAdmin(admin(keys.consoleAdminToken()));
        assertThat(console.account()).isEqualTo("svc_uqp_console");

        assertFailure(() -> auth.authenticateConsoleAdmin(admin(token("svc_etl"))), 403, "ADMIN_ONLY");
        assertFailure(() -> auth.authenticateConsoleAdmin(adminRequest(Map.of())), 401, "MISSING_TOKEN");
        // A person token is refused before any SSO call
        assertFailure(() -> auth.authenticateConsoleAdmin(admin("person-alice")), 403, "ADMIN_ONLY");
        assertThat(ssoCalls.get()).isZero();
        // A disabled console account loses management access too
        Map<String, ServiceAccountMeta> accounts = new HashMap<>(defaultAccounts());
        accounts.put("svc_uqp_console", serviceAccount("svc_uqp_console", "CONSOLE", false));
        UqpAuthService disabled = analytic(analyticSnapshot(accounts, Set.of(), Map.of(), Map.of(), ALLOWED));
        assertFailure(() -> disabled.authenticateConsoleAdmin(admin(keys.consoleAdminToken())), 401, "REVOKED");
    }

    @Test
    void narrowingTheNetworkListDoesNotLockTheConsoleOut()
    {
        // Round-2 item d: the console's admin calls skip the analytic network check; query callers do not
        UqpAuthService auth = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of("192.168.0.0/16")));
        assertThat(auth.authenticateConsoleAdmin(admin(keys.consoleAdminToken())).account()).isEqualTo("svc_uqp_console");
        UqpAuthService nobody = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of()));
        assertThat(nobody.authenticateConsoleAdmin(adminRequest(bearer(keys.consoleAdminToken()))).account()).isEqualTo("svc_uqp_console");
        assertThat(audit.records("TRUSTED_ACCESS")).isEmpty();

        assertFailure(() -> auth.authenticateRequest(query(token("svc_etl"))), 403, "SOURCE_NOT_ALLOWED");
        // Only the console's own account gets past the admin check at all
        assertFailure(() -> auth.authenticateConsoleAdmin(admin(token("svc_etl"))), 403, "ADMIN_ONLY");
    }

    @Test
    void servingModeHasNoManagementIdentity()
    {
        UqpAuthService auth = serving(servingSnapshot(Set.of(), List.of("0.0.0.0/0")));
        assertFailure(() -> auth.authenticateConsoleAdmin(admin(keys.consoleAdminToken())), 403, "WRONG_ENTRY");
    }

    @Test
    void rejectsRevokedExpiredAndForeignTokens()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withJWTId("jti-revoked")))), 401, "REVOKED");

        Instant past = Instant.now().minusSeconds(3600);
        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl")
                .withIssuedAt(Date.from(past.minusSeconds(60)))
                .withExpiresAt(Date.from(past))))), 401, "TOKEN_EXPIRED");

        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withKeyId("unknown")))), 401, "BAD_TOKEN");

        AuthFailureException wrongAudience = assertFailure(
                () -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withAudience("uqp-backend")))), 401, "BAD_TOKEN");
        assertThat(wrongAudience.getMessage()).contains("aud");

        String forged = keys.consoleToken("svc_etl").sign(Algorithm.HMAC256("not-the-console-key"));
        assertFailure(() -> auth.authenticateRequest(query(forged)), 401, "BAD_TOKEN");
    }

    @Test
    void requiresExpiryAndTokenId()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        String noExpiry = keys.sign(JWT.create()
                .withKeyId("c1")
                .withIssuer("uqp-console")
                .withAudience("uqp-gateway")
                .withSubject("svc_etl")
                .withJWTId("jti-1")
                .withIssuedAt(Date.from(Instant.now())));
        assertThat(assertFailure(() -> auth.authenticateRequest(query(noExpiry)), 401, "BAD_TOKEN").getMessage()).contains("exp");

        String noJti = keys.sign(JWT.create()
                .withKeyId("c1")
                .withIssuer("uqp-console")
                .withAudience("uqp-gateway")
                .withSubject("svc_etl")
                .withIssuedAt(Date.from(Instant.now()))
                .withExpiresAt(Date.from(Instant.now().plusSeconds(300))));
        assertThat(assertFailure(() -> auth.authenticateRequest(query(noJti)), 401, "BAD_TOKEN").getMessage()).contains("jti");
    }

    @Test
    void toleratesSmallClockSkewOnly()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        // The console's clock may run a few seconds ahead of the gateway's
        String slightlyAhead = keys.sign(keys.consoleToken("svc_etl").withIssuedAt(Date.from(Instant.now().plusSeconds(10))));
        assertThat(auth.authenticateRequest(query(slightlyAhead)).account()).isEqualTo("svc_etl");

        String farAhead = keys.sign(keys.consoleToken("svc_etl")
                .withIssuedAt(Date.from(Instant.now().plusSeconds(600)))
                .withExpiresAt(Date.from(Instant.now().plusSeconds(900))));
        assertThat(assertFailure(() -> auth.authenticateRequest(query(farAhead)), 401, "BAD_TOKEN").getMessage()).contains("时钟");
    }

    @Test
    void onlyConsoleIssuedJwtsTakeTheServiceAccountPath()
            throws Exception
    {
        UqpAnalyticConfigStore store = store(defaultSnapshot());
        Jdbi jdbi = mock(Jdbi.class);
        when(jdbi.withHandle(any())).thenReturn(Optional.empty());
        when(store.getJdbi()).thenReturn(jdbi);
        UqpAuthService auth = new UqpAuthService(analyticConfig(), store, null, inactiveSso(), audit);

        // A JWT-format SSO token goes to introspection instead of failing with an unknown key id
        String ssoJwt = JWT.create().withIssuer("https://sso.example").withSubject("alice").sign(Algorithm.HMAC256("sso-secret"));
        assertFailure(() -> auth.authenticateRequest(query(ssoJwt)), 401, "BAD_TOKEN");
        assertThat(ssoCalls.get()).isEqualTo(1);
    }

    @Test
    void personTokenIsMappedAndRevocableByPerson()
            throws Exception
    {
        Instant firstVerified = Instant.now().minusSeconds(60);
        PersonTokenWindow window = new PersonTokenWindow("alice", firstVerified, firstVerified.plusSeconds(12 * 3600));

        UqpAnalyticConfigStore store = store(defaultSnapshot());
        Jdbi jdbi = mock(Jdbi.class);
        when(jdbi.withHandle(any())).thenReturn(Optional.empty(), window);
        when(store.getJdbi()).thenReturn(jdbi);
        UqpAuthService auth = new UqpAuthService(analyticConfig(), store, null, activeSso("alice"), audit);

        AuthenticatedIdentity alice = auth.authenticateRequest(query("person-alice"));
        assertThat(alice.account()).isEqualTo("alice");
        assertThat(alice.accountType()).isEqualTo(AccountType.PERSON);
        assertThat(alice.workload()).isEqualTo("ADHOC");

        // Revoking the person after the token's first verification blocks the cached mapping too
        AnalyticSnapshot revoked = analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of("alice", firstVerified.plusSeconds(1)), ALLOWED);
        when(store.getSnapshot()).thenReturn(revoked);
        assertFailure(() -> auth.authenticateRequest(query("person-alice")), 401, "REVOKED");
    }

    @Test
    void personTokenRespectsSsoExpiryAndRejectsExpiredIntrospection()
            throws Exception
    {
        UqpAnalyticConfigStore store = store(defaultSnapshot());
        Jdbi jdbi = mock(Jdbi.class);
        when(jdbi.withHandle(any())).thenReturn(Optional.empty());
        when(store.getJdbi()).thenReturn(jdbi);

        // Already-expired token from SSO introspection is rejected without writing uqp_token_map
        TokenAuthenticator expiredSso = rawToken -> new PersonTokenValidation(true, "alice", Instant.now().minusSeconds(5));
        UqpAuthService expiredAuth = new UqpAuthService(analyticConfig(), store, null, expiredSso, audit);
        assertFailure(() -> expiredAuth.authenticateRequest(query("expired-sso-token")), 401, "TOKEN_EXPIRED");

        // Active token with an SSO expiry earlier than personTokenTtl binds :tokenExp with LEAST(...)
        Instant ssoExp = Instant.now().plusSeconds(300);
        AtomicReference<String> executedSql = new AtomicReference<>();
        AtomicReference<Object> boundTokenExp = new AtomicReference<>();
        Handle handle = mock(Handle.class);
        Update update = mock(Update.class);
        when(handle.createUpdate(anyString())).thenAnswer(inv -> {
            executedSql.set(inv.getArgument(0));
            return update;
        });
        when(update.bind(anyString(), anyString())).thenReturn(update);
        when(update.bind(anyString(), anyLong())).thenReturn(update);
        when(update.bind(anyString(), any(Object.class))).thenAnswer(inv -> {
            if ("tokenExp".equals(inv.getArgument(0))) {
                boundTokenExp.set(inv.getArgument(1));
            }
            return update;
        });
        when(update.execute()).thenReturn(1);
        Query selectQuery = mock(Query.class);
        @SuppressWarnings("unchecked")
        ResultIterable<PersonTokenWindow> iterable = mock(ResultIterable.class);
        when(handle.createQuery(anyString())).thenReturn(selectQuery);
        when(selectQuery.bind(anyString(), anyString())).thenReturn(selectQuery);
        when(selectQuery.map(any(RowMapper.class))).thenReturn(iterable);
        when(iterable.findOne()).thenReturn(Optional.empty());
        when(iterable.one()).thenReturn(new PersonTokenWindow("alice", Instant.now(), ssoExp));

        Jdbi capJdbi = mock(Jdbi.class);
        when(capJdbi.withHandle(any())).thenAnswer(inv -> inv.<HandleCallback<?, ?>>getArgument(0).withHandle(handle));
        when(store.getJdbi()).thenReturn(capJdbi);

        TokenAuthenticator shortLivedSso = rawToken -> new PersonTokenValidation(true, "alice", ssoExp);
        UqpAuthService shortAuth = new UqpAuthService(analyticConfig(), store, null, shortLivedSso, audit);
        assertThat(shortAuth.authenticateRequest(query("short-lived-sso-token")).account()).isEqualTo("alice");
        assertThat(executedSql.get()).contains("LEAST(");
        assertThat(boundTokenExp.get()).isEqualTo(LocalDateTime.ofInstant(ssoExp, ZoneOffset.UTC));
    }

    @Test
    void personTokenWindowIsReadAsUtcWallClock()
            throws Exception
    {
        // uqp_token_map stores UTC wall-clock DATETIME values; the JVM zone must not shift them
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 2, 0, 0);
        LocalDateTime validUntil = first.plusHours(12);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("account")).thenReturn("alice");
        when(rs.getObject("first_verified_at", LocalDateTime.class)).thenReturn(first);
        when(rs.getObject("valid_until", LocalDateTime.class)).thenReturn(validUntil);
        when(rs.getTimestamp(anyString())).thenReturn(Timestamp.valueOf(first));

        PersonTokenWindow window = UqpAuthService.readPersonTokenWindow(rs);

        assertThat(window.firstVerifiedAt()).isEqualTo(first.toInstant(ZoneOffset.UTC));
        assertThat(window.validUntil()).isEqualTo(validUntil.toInstant(ZoneOffset.UTC));
        verify(rs, never()).getTimestamp(anyString());
    }

    @Test
    void trustedTokenSkipsTheNetworkCheckAndIsAuditedEveryTime()
    {
        AnalyticSnapshot snapshot = analyticSnapshot(defaultAccounts(), Set.of(), Map.of("jti-trusted", "trusted"), Map.of(), List.of("192.168.0.0/16"));
        UqpAuthService auth = analytic(snapshot);
        String trusted = keys.sign(keys.consoleToken("svc_etl").withJWTId("jti-trusted"));

        HttpServletRequest catalogs = request("GET", "/uqp/v1/catalogs", CLIENT_IP, bearer(trusted));
        AuthenticatedIdentity identity = auth.authenticateRequest(catalogs);
        auth.authenticateRequest(catalogs);

        assertThat(identity.level()).isEqualTo("trusted");
        assertThat(audit.records("TRUSTED_ACCESS")).hasSize(2);
        Map<String, Object> record = audit.records("TRUSTED_ACCESS").getFirst();
        assertThat(record)
                .containsEntry("account", "svc_etl")
                .containsEntry("jti", "jti-trusted")
                .containsEntry("clientIp", CLIENT_IP)
                .containsEntry("method", "GET")
                .containsEntry("path", "/uqp/v1/catalogs")
                .containsEntry("entry", "analytic");

        // The same caller with a standard token is held to the network list
        assertFailure(() -> auth.authenticateRequest(query(token("svc_etl"))), 403, "SOURCE_NOT_ALLOWED");
        assertThat(audit.records("TRUSTED_ACCESS")).hasSize(2);
    }

    @Test
    void rejectsUnknownVerificationLevel()
    {
        AnalyticSnapshot snapshot = analyticSnapshot(defaultAccounts(), Set.of(), Map.of("jti-odd", "gold"), Map.of(), ALLOWED);
        UqpAuthService auth = analytic(snapshot);
        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withJWTId("jti-odd")))), 401, "UNKNOWN_LEVEL");
    }

    @Test
    void readsAConsoleKeyInPkcs1Form()
            throws Exception
    {
        // "BEGIN RSA PUBLIC KEY" (PKCS#1) works as issued, without converting it to X.509 first
        KeyPair console = rsaKeyPair();
        Path keyDir = Files.createDirectories(tempDir.resolve("pkcs1-console-keys"));
        writePkcs1Pem(keyDir.resolve(CONSOLE_KID + ".pem"), console.getPublic());
        UqpConfig config = UqpConfig.fromProperties(Map.of(
                "uqp.mode", "analytic",
                "uqp.auth.service-token.key-dir", keyDir.toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString()));
        UqpAuthService auth = new UqpAuthService(config, store(defaultSnapshot()), null, inactiveSso(), audit);

        String token = keys.consoleToken("svc_etl").sign(Algorithm.RSA256(null, (RSAPrivateKey) console.getPrivate()));
        assertThat(auth.authenticateRequest(query(token)).account()).isEqualTo("svc_etl");
    }

    @Test
    void sourceNetworkCheckFailsClosed()
    {
        UqpAuthService outside = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of("192.168.0.0/16")));
        assertFailure(() -> outside.authenticateRequest(query(token("svc_etl"))), 403, "SOURCE_NOT_ALLOWED");

        // An empty list no longer means 0.0.0.0/0
        UqpAuthService empty = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of()));
        assertFailure(() -> empty.authenticateRequest(query(token("svc_etl"))), 403, "SOURCE_NOT_ALLOWED");

        UqpAuthService open = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of("0.0.0.0/0")));
        assertThat(open.authenticateRequest(query(token("svc_etl"))).account()).isEqualTo("svc_etl");

        // Jetty 12 reports an IPv6 peer in brackets; it is still checked against the list
        UqpAuthService ipv6 = analytic(analyticSnapshot(defaultAccounts(), Set.of(), Map.of(), Map.of(), List.of("2001:db8::/32")));
        HttpServletRequest fromIpv6 = request("POST", "/v1/statement", "[2001:db8::5]", bearer(token("svc_etl")));
        assertThat(ipv6.authenticateRequest(fromIpv6).clientIp()).isEqualTo("[2001:db8::5]");
        HttpServletRequest outsideIpv6 = request("POST", "/v1/statement", "[2001:db9::5]", bearer(token("svc_etl")));
        assertFailure(() -> ipv6.authenticateRequest(outsideIpv6), 403, "SOURCE_NOT_ALLOWED");
    }

    @Test
    void clientIpComesFromTheRelayHeaderOnlyForTrustedRelaysAndIpLiterals()
    {
        UqpAuthService auth = analytic(defaultSnapshot());

        // Trusted relay (10.9.0.0/16) with a literal: rightmost untrusted IP wins (anti-spoofing)
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", "10.244.3.4")))).isEqualTo("10.244.3.4");
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", " 10.244.3.4 , 1.2.3.4")))).isEqualTo("1.2.3.4");
        // Multi-hop trusted relay chain skips trusted proxies right-to-left
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", "1.2.3.4, 10.244.3.4, 10.9.0.8")))).isEqualTo("10.244.3.4");
        // Missing or blank header from trusted proxy fails closed (never falls back to remoteAddr)
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of()))).isEmpty();
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", "   ")))).isEmpty();
        // Trusted relay with a host name or malformed rightmost entry: unknown source, never a DNS lookup
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", "attacker.example.com")))).isEmpty();
        assertThat(auth.extractClientIp(request("GET", "/v1/info", "10.9.0.7", Map.of("X-Real-IP", "10.244.3.4, not-an-ip")))).isEmpty();
        // Direct caller: its own header is ignored
        assertThat(auth.extractClientIp(request("GET", "/v1/info", CLIENT_IP, Map.of("X-Real-IP", "10.244.9.9")))).isEqualTo(CLIENT_IP);

        HttpServletRequest viaRelay = request("POST", "/v1/statement", "10.9.0.7", Map.of(
                "Authorization", "Bearer " + token("svc_etl"),
                "X-Real-IP", "not-an-ip"));
        assertFailure(() -> auth.authenticateRequest(viaRelay), 403, "SOURCE_NOT_ALLOWED");
        // Trusted proxy with missing header also fails source check
        HttpServletRequest viaRelayMissingHeader = request("POST", "/v1/statement", "10.9.0.7", Map.of(
                "Authorization", "Bearer " + token("svc_etl")));
        assertFailure(() -> auth.authenticateRequest(viaRelayMissingHeader), 403, "SOURCE_NOT_ALLOWED");
    }

    @Test
    void requiresBearerToken()
    {
        UqpAuthService auth = analytic(defaultSnapshot());
        assertFailure(() -> auth.authenticateRequest(request("POST", "/v1/statement", CLIENT_IP, Map.of())), 401, "MISSING_TOKEN");
        assertFailure(() -> auth.authenticateRequest(request("POST", "/v1/statement", CLIENT_IP, Map.of("Authorization", "Basic YTpi"))), 401, "MISSING_TOKEN");
        assertFailure(() -> auth.authenticateRequest(request("POST", "/v1/statement", CLIENT_IP, Map.of("Authorization", "Bearer  "))), 401, "MISSING_TOKEN");
    }

    @Test
    void publishesRejectedRecordsWithStage()
    {
        UqpAuthService auth = analytic(defaultSnapshot());
        HttpServletRequest call = request("GET", "/uqp/v1/usage", CLIENT_IP, Map.of());

        auth.publishRejected(call, new AuthFailureException(401, "MISSING_TOKEN", "x", CLIENT_IP));
        auth.publishRejected(call, new AuthFailureException(403, "SOURCE_NOT_ALLOWED", "x", CLIENT_IP));

        assertThat(audit.records("REJECTED")).extracting(r -> r.get("stage")).containsExactly("AUTH", "SOURCE");
        assertThat(audit.records("REJECTED").getFirst())
                .containsEntry("reason", "MISSING_TOKEN")
                .containsEntry("httpStatus", 401)
                .containsEntry("path", "/uqp/v1/usage");
    }

    @Test
    void servingEntryAcceptsOnlyServingWorkloadClaims()
    {
        UqpAuthService auth = serving(servingSnapshot(Set.of(), List.of("0.0.0.0/0")));

        assertThat(auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_web").withClaim("workload", "SERVING").withClaim("wl", "SERVING"))))
                .workload()).isEqualTo("SERVING");
        // Tokens from before the console wrote "wl" carry only "workload"
        assertThat(auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_web").withClaim("workload", "SERVING")))).account())
                .isEqualTo("svc_web");

        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withClaim("workload", "ETL").withClaim("wl", "ETL")))), 403, "WRONG_ENTRY");
        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_etl").withClaim("workload", "ETL")))), 403, "WRONG_ENTRY");
        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_web")))), 403, "WRONG_ENTRY");
        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_web").withClaim("workload", "SERVING").withClaim("wl", "ETL")))), 403, "WRONG_ENTRY");
    }

    @Test
    void servingEntryRejectsRevokedTokensAndPersonTokens()
    {
        UqpAuthService auth = serving(servingSnapshot(Set.of("jti-gone"), List.of("0.0.0.0/0")));

        assertFailure(() -> auth.authenticateRequest(query(keys.sign(keys.consoleToken("svc_web").withJWTId("jti-gone").withClaim("workload", "SERVING")))), 401, "REVOKED");
        assertFailure(() -> auth.authenticateRequest(query("person-alice")), 403, "WRONG_ENTRY");
    }

    @Test
    void servingEntryTakesOnlyAccountsTheSnapshotListsAsActiveServing()
    {
        // Disabling an account in the console stops its tokens on the website entry with the next snapshot
        UqpAuthService auth = serving(servingSnapshot(Set.of(), List.of("0.0.0.0/0")));
        assertThat(auth.authenticateRequest(query(servingToken("svc_web"))).account()).isEqualTo("svc_web");
        assertFailure(() -> auth.authenticateRequest(query(servingToken("svc_web_disabled"))), 401, "REVOKED");
        assertFailure(() -> auth.authenticateRequest(query(servingToken("svc_web_moved"))), 401, "REVOKED");
        assertFailure(() -> auth.authenticateRequest(query(servingToken("svc_deleted"))), 401, "REVOKED");

        // Before any snapshot (not ready) nobody is admitted
        assertFailure(() -> serving(ServingSnapshot.EMPTY).authenticateRequest(query(servingToken("svc_web"))), 401, "REVOKED");
    }

    @Test
    void servingEntryChecksTheWebsiteNetworks()
    {
        UqpAuthService auth = serving(servingSnapshot(Set.of(), List.of("192.168.0.0/16")));
        assertFailure(() -> auth.authenticateRequest(query(servingToken("svc_web"))), 403, "SOURCE_NOT_ALLOWED");
    }

    @Test
    void dedicatedServingGatewayAdmitsOwnerTenantAndRejectsOtherTenants()
    {
        ServingSnapshot snap = new ServingSnapshot("v1", List.of("0.0.0.0/0"),
                Map.of(
                        "svc_bi_web", new ServingAccount("ACTIVE", "SERVING", "bi"),
                        "svc_ops_web", new ServingAccount("ACTIVE", "SERVING", "ops"),
                        "svc_pub_web", new ServingAccount("ACTIVE", "SERVING")),
                Set.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        UqpAuthService auth = serving(snap, "bi");

        assertThat(auth.authenticateRequest(query(servingToken("svc_bi_web"))).account()).isEqualTo("svc_bi_web");

        AuthFailureException opsMismatch = assertFailure(
                () -> auth.authenticateRequest(query(servingToken("svc_ops_web"))), 403, "TENANT_GATEWAY_MISMATCH");
        @SuppressWarnings("unchecked")
        Map<String, Object> opsBody = (Map<String, Object>) opsMismatch.toResponse().getEntity();
        assertThat(opsBody)
                .containsEntry("code", "TENANT_GATEWAY_MISMATCH")
                .containsEntry("clientIp", CLIENT_IP)
                .containsEntry("ownerTenant", "bi")
                .containsEntry("tenant", "ops");

        AuthFailureException pubMismatch = assertFailure(
                () -> auth.authenticateRequest(query(servingToken("svc_pub_web"))), 403, "TENANT_GATEWAY_MISMATCH");
        @SuppressWarnings("unchecked")
        Map<String, Object> pubBody = (Map<String, Object>) pubMismatch.toResponse().getEntity();
        assertThat(pubBody)
                .containsEntry("ownerTenant", "bi")
                .containsEntry("tenant", "public");
    }

    @Test
    void sharedServingGatewayRedirectsTenantsWithDedicatedGatewayAndAdmitsOthers()
    {
        String biServingUrl = "https://serving-bi.uqp.local:8443";
        ServingSnapshot snap = new ServingSnapshot("v1", List.of("0.0.0.0/0"),
                Map.of(
                        "svc_bi_web", new ServingAccount("ACTIVE", "SERVING", "bi"),
                        "svc_ops_web", new ServingAccount("ACTIVE", "SERVING", "ops"),
                        "svc_pub_web", new ServingAccount("ACTIVE", "SERVING")),
                Set.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of("bi", new TenantGatewayMeta("bi", "serving", "uqp-gw-serving-bi", biServingUrl)));
        UqpAuthService auth = serving(snap);

        AuthFailureException redirected = assertFailure(
                () -> auth.authenticateRequest(query(servingToken("svc_bi_web"))), 403, "USE_DEDICATED_GATEWAY");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) redirected.toResponse().getEntity();
        assertThat(body)
                .containsEntry("code", "USE_DEDICATED_GATEWAY")
                .containsEntry("clientIp", CLIENT_IP)
                .containsEntry("dedicatedUrl", biServingUrl)
                .containsEntry("tenant", "bi");
        assertThat(redirected.getMessage()).contains(biServingUrl);

        // Other tenants remain admitted on the shared serving gateway
        assertThat(auth.authenticateRequest(query(servingToken("svc_ops_web"))).account()).isEqualTo("svc_ops_web");
        assertThat(auth.authenticateRequest(query(servingToken("svc_pub_web"))).account()).isEqualTo("svc_pub_web");
    }

    private static String servingToken(String account)
    {
        return keys.sign(keys.consoleToken(account).withClaim("workload", "SERVING").withClaim("wl", "SERVING"));
    }

    private static AuthFailureException assertFailure(Runnable call, int status, String reason)
    {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).as("expected %s %s", status, reason).isInstanceOf(AuthFailureException.class);
        AuthFailureException failure = (AuthFailureException) thrown;
        assertThat(failure.reason()).as(failure.getMessage()).isEqualTo(reason);
        assertThat(failure.httpStatus()).as(failure.getMessage()).isEqualTo(status);
        return failure;
    }

    private static String token(String account)
    {
        return keys.sign(keys.consoleToken(account));
    }

    private static HttpServletRequest query(String token)
    {
        return request("POST", "/v1/statement", CLIENT_IP, bearer(token));
    }

    private static HttpServletRequest admin(String token)
    {
        return adminRequest(bearer(token));
    }

    private static HttpServletRequest adminRequest(Map<String, String> headers)
    {
        return request("GET", "/gateway/backend/all", CLIENT_IP, headers);
    }

    private static Map<String, ServiceAccountMeta> defaultAccounts()
    {
        return Map.of(
                "svc_etl", serviceAccount("svc_etl", "ETL", true),
                "svc_agent", serviceAccount("svc_agent", "AGENT", true),
                "svc_web", serviceAccount("svc_web", "SERVING", true),
                "svc_adhoc", serviceAccount("svc_adhoc", "ADHOC", true),
                "svc_disabled", serviceAccount("svc_disabled", "ETL", false),
                "svc_uqp_console", serviceAccount("svc_uqp_console", "CONSOLE", true));
    }

    private static AnalyticSnapshot defaultSnapshot()
    {
        return analyticSnapshot(defaultAccounts(), Set.of("jti-revoked"), Map.of(), Map.of(), ALLOWED);
    }

    private static UqpConfig analyticConfig()
    {
        return UqpConfig.fromProperties(Map.of(
                "uqp.mode", "analytic",
                "uqp.auth.service-token.key-dir", keys.consoleKeyDir().toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString(),
                "uqp.access.trusted-proxy-cidrs", "10.9.0.0/16"));
    }

    private static UqpAnalyticConfigStore store(AnalyticSnapshot snapshot)
    {
        UqpAnalyticConfigStore store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(snapshot);
        return store;
    }

    private UqpAuthService analytic(AnalyticSnapshot snapshot)
    {
        return new UqpAuthService(analyticConfig(), store(snapshot), null, inactiveSso(), audit);
    }

    private UqpAuthService serving(ServingSnapshot snapshot)
    {
        return serving(snapshot, "");
    }

    private UqpAuthService serving(ServingSnapshot snapshot, String ownerTenant)
    {
        Map<String, String> props = new HashMap<>(Map.of(
                "uqp.mode", "serving",
                "uqp.auth.service-token.key-dir", keys.consoleKeyDir().toString(),
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString()));
        if (ownerTenant != null && !ownerTenant.isEmpty()) {
            props.put("uqp.owner-tenant", ownerTenant);
        }
        UqpConfig config = UqpConfig.fromProperties(props);
        UqpServingSnapshotStore store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(snapshot);
        return new UqpAuthService(config, null, store, null, audit);
    }

    // The console lists only ACTIVE SERVING accounts; a hand-written seed might still list others
    private static ServingSnapshot servingSnapshot(Set<String> revokedJtis, List<String> allowedNetworks)
    {
        return new ServingSnapshot("v1", allowedNetworks,
                Map.of("svc_web", new ServingAccount("ACTIVE", "SERVING"),
                        "svc_web_disabled", new ServingAccount("DISABLED", "SERVING"),
                        "svc_web_moved", new ServingAccount("ACTIVE", "ETL")),
                revokedJtis, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    private TokenAuthenticator inactiveSso()
    {
        return rawToken -> {
            ssoCalls.incrementAndGet();
            return new PersonTokenValidation(false, null, null);
        };
    }

    private TokenAuthenticator activeSso(String account)
    {
        return rawToken -> {
            ssoCalls.incrementAndGet();
            return new PersonTokenValidation(true, account, Instant.now().plusSeconds(1800));
        };
    }
}
