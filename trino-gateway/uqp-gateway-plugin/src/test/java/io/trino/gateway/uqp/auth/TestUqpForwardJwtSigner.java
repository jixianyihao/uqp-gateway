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
import com.auth0.jwt.interfaces.DecodedJWT;
import io.trino.gateway.uqp.UqpTestSupport.TestingKeys;
import io.trino.gateway.uqp.config.UqpConfig;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static io.trino.gateway.uqp.UqpTestSupport.createKeys;
import static io.trino.gateway.uqp.UqpTestSupport.request;
import static io.trino.gateway.uqp.UqpTestSupport.rsaKeyPair;
import static io.trino.gateway.uqp.UqpTestSupport.writePkcs1Pem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

class TestUqpForwardJwtSigner
{
    private static final String QUERY_ID = "20261201_101500_00042_abcde";

    @TempDir
    static Path tempDir;
    private static TestingKeys keys;
    private static UqpForwardJwtSigner signer;

    @BeforeAll
    static void createSigner()
            throws Exception
    {
        keys = createKeys(tempDir);
        signer = new UqpForwardJwtSigner(UqpConfig.fromProperties(Map.of(
                "uqp.forward-sign.key-dir", keys.signKeyDir().toString(),
                "uqp.forward-sign.active-kid", "k1")));
    }

    @Test
    void submissionIsSignedAsTheVerifiedAccount()
    {
        HttpServletRequest submit = request("POST", "/v1/statement", "10.0.0.1", Map.of(
                "Authorization", "Bearer client-token",
                "X-Trino-User", "mallory",
                "X-Forwarded-For", "6.6.6.6"));
        when(submit.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).thenReturn("alice");

        HttpServletRequest forwarded = signer.authenticate(submit);

        assertThat(backendToken(forwarded).getSubject()).isEqualTo("alice");
        assertThat(forwarded.getHeader("X-Trino-User")).isEqualTo("alice");
        assertThat(forwarded.getHeader("X-Forwarded-For")).isNull();
    }

    @Test
    void theClientsOriginalUserNeverReachesTheBackend()
    {
        // trino-cli 484 sends its local user name as X-Trino-Original-User; passed on, Trino refuses the query with
        // "User alice cannot impersonate user <local user>"
        Map<String, String> clientHeaders = Map.of(
                "Authorization", "Bearer client-token",
                "X-Trino-User", "uqp",
                "X-Trino-Original-User", "uqp",
                "X-Trino-Original-Roles", "system=ROLE{admin}",
                "X-Trino-Path", "lake.secret",
                "X-Trino-Role", "system=ROLE{admin}",
                "X-Trino-Extra-Credential", "k=v",
                "X-Trino-Prepared-Statement", "p1=SELECT%201",
                "X-Trino-Transaction-Id", "tx-1",
                "X-Trino-Resource-Estimate", "EXECUTION_TIME=1d");
        HttpServletRequest submit = withHeaderLists(request("POST", "/v1/statement", "10.0.0.1", clientHeaders), clientHeaders);
        when(submit.getAttribute(UqpForwardJwtSigner.ATTR_VERIFIED_ACCOUNT)).thenReturn("alice");
        HttpServletRequest page = withHeaderLists(request("GET", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2", "10.0.0.1", clientHeaders), clientHeaders);

        List<String> strippedHeaders = List.of(
                "X-Trino-Original-Roles",
                "X-Trino-Path",
                "X-Trino-Role",
                "X-Trino-Extra-Credential",
                "X-Trino-Prepared-Statement",
                "X-Trino-Transaction-Id",
                "X-Trino-Resource-Estimate");
        for (HttpServletRequest forwarded : List.of(signer.authenticate(submit), signer.authenticate(page))) {
            String subject = backendToken(forwarded).getSubject();
            assertThat(List.of(forwarded.getHeader("X-Trino-User"), forwarded.getHeader("X-Trino-Original-User"))).containsExactly(subject, subject);
            assertThat(Collections.list(forwarded.getHeaders("X-Trino-Original-User"))).containsExactly(subject);
            for (String stripped : strippedHeaders) {
                assertThat(forwarded.getHeader(stripped)).as(stripped).isNull();
                assertThat(Collections.list(forwarded.getHeaderNames())).as(stripped).doesNotContain(stripped);
            }
        }
    }

    /** The proxy copies headers through getHeaderNames and getHeaders, which the shared request mock leaves unset. */
    private static HttpServletRequest withHeaderLists(HttpServletRequest request, Map<String, String> headers)
    {
        when(request.getHeaderNames()).thenAnswer(_ -> Collections.enumeration(headers.keySet()));
        headers.forEach((name, value) -> when(request.getHeaders(name)).thenAnswer(_ -> Collections.enumeration(List.of(value))));
        return request;
    }

    @Test
    void pagingCancelAndHeartbeatUseTheInternalIdentity()
    {
        List<List<String>> calls = List.of(
                List.of("GET", "/v1/statement/queued/" + QUERY_ID + "/y0f3a9c/1"),
                List.of("GET", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("GET", "/v1/statement/executing/20261201_101500_00042_dbsg1x0/xa1b2c3d4e5f6/0"),
                List.of("HEAD", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("DELETE", "/v1/statement/queued/" + QUERY_ID + "/y0f3a9c/1"),
                List.of("DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/3/y0f3a9c/2"));
        for (List<String> call : calls) {
            HttpServletRequest forwarded = signer.authenticate(request(call.get(0), call.get(1), "10.0.0.1", Map.of("Authorization", "Bearer client-token")));
            assertThat(backendToken(forwarded).getSubject()).as(call.toString()).isEqualTo(UqpForwardJwtSigner.INTERNAL_SUBJECT);
        }
        assertThat(UqpForwardJwtSigner.extractPagingQueryId("GET", "/v1/statement/queued/" + QUERY_ID + "/y0f3a9c/1")).isEqualTo(QUERY_ID);
        assertThat(UqpForwardJwtSigner.extractPagingQueryId("DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/3/y0f3a9c/2")).isEqualTo(QUERY_ID);
        assertThat(UqpForwardJwtSigner.extractPagingQueryId("GET", "/v1/statement/executing/20261201_101500_00042_dbsg1x0/xa1b2c3d4e5f6/0"))
                .isEqualTo("20261201_101500_00042_dbsg1x0");
        assertThat(UqpForwardJwtSigner.extractPagingQueryId("POST", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2")).isNull();
        assertThat(UqpForwardJwtSigner.extractPagingQueryId("GET", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2/extra")).isNull();
    }

    @Test
    void refusesToSignRequestsThatSkippedGovernance()
    {
        List<List<String>> calls = List.of(
                List.of("POST", "/v1/statement"),
                List.of("POST", "/v1/statement/"),
                List.of("POST", "/v1/statement/x"),
                List.of("POST", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("PUT", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("GET", "/v1/statement"),
                List.of("GET", "/v1/statement/other/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("GET", "/v1/statement/executing/not_a_query_id"),
                List.of("GET", "/v1/statement/executing/" + QUERY_ID),
                List.of("GET", "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/notanumber"),
                List.of("DELETE", "/v1/statement/executing/partialCancel/" + QUERY_ID + "/y0f3a9c/2"),
                List.of("GET", "/v1/statement/executing/20261201_000000_00001_uqpaabcd_invalid/abc/1"),
                List.of("GET", "/v1/query/" + QUERY_ID),
                List.of("POST", "/v1/info"));
        for (List<String> call : calls) {
            assertThatThrownBy(() -> signer.authenticate(request(call.get(0), call.get(1), "10.0.0.1", Map.of())))
                    .as(call.toString())
                    .isInstanceOfSatisfying(WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(403));
        }
    }

    @Test
    void versionProbeCarriesNoCredential()
    {
        HttpServletRequest forwarded = signer.authenticate(request("GET", "/v1/info", "10.0.0.1", Map.of("Authorization", "Bearer client-token")));

        assertThat(forwarded.getHeader("Authorization")).isNull();
        assertThat(forwarded.getHeader("X-Trino-User")).isNull();
    }

    @Test
    void reusesTheSignedTokenPerSubject()
    {
        String paging = signer.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT);
        assertThat(signer.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT)).isSameAs(paging);
        assertThat(signer.signForSubject("alice")).isNotEqualTo(paging);

        DecodedJWT token = verify(paging);
        assertThat(token.getKeyId()).isEqualTo("k1");
        assertThat(Duration.between(token.getIssuedAtAsInstant(), token.getExpiresAtAsInstant())).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void readsASigningKeyInPkcs1Form()
            throws Exception
    {
        // "BEGIN RSA PRIVATE KEY" (PKCS#1) works as issued, without converting it to PKCS#8 first
        KeyPair pair = rsaKeyPair();
        Path keyDir = Files.createDirectories(tempDir.resolve("pkcs1-sign"));
        writePkcs1Pem(keyDir.resolve("k1.key"), pair.getPrivate());
        UqpForwardJwtSigner pkcs1Signer = new UqpForwardJwtSigner(UqpConfig.fromProperties(Map.of(
                "uqp.forward-sign.key-dir", keyDir.toString(),
                "uqp.forward-sign.active-kid", "k1")));

        assertThat(pkcs1Signer.isReady()).isTrue();
        DecodedJWT token = JWT.require(Algorithm.RSA256((RSAPublicKey) pair.getPublic(), null))
                .withIssuer("uqp-gateway")
                .build()
                .verify(pkcs1Signer.signForSubject("alice"));
        assertThat(token.getSubject()).isEqualTo("alice");
    }

    @Test
    void missingKeyFailsInsteadOfSigning()
    {
        UqpForwardJwtSigner noKey = new UqpForwardJwtSigner(UqpConfig.fromProperties(Map.of(
                "uqp.forward-sign.key-dir", tempDir.resolve("missing").toString())));

        assertThat(noKey.isReady()).isFalse();
        assertThatThrownBy(() -> noKey.signForSubject(UqpForwardJwtSigner.INTERNAL_SUBJECT)).isInstanceOf(IllegalStateException.class);
    }

    private static DecodedJWT backendToken(HttpServletRequest forwarded)
    {
        String header = forwarded.getHeader("Authorization");
        assertThat(header).startsWith("Bearer ");
        return verify(header.substring("Bearer ".length()));
    }

    private static DecodedJWT verify(String token)
    {
        return JWT.require(Algorithm.RSA256(keys.signPublicKey(), null))
                .withIssuer("uqp-gateway")
                .withAudience("uqp-backend")
                .build()
                .verify(token);
    }
}
