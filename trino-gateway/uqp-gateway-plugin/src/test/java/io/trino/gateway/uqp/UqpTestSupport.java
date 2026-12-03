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
package io.trino.gateway.uqp;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTCreator;
import com.auth0.jwt.algorithms.Algorithm;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import jakarta.servlet.http.HttpServletRequest;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Shared fixtures for the plugin tests: key files on disk, console-signed tokens, request mocks and an audit recorder.
 */
public final class UqpTestSupport
{
    public static final String CONSOLE_KID = "c1";
    public static final String SIGN_KID = "k1";

    private UqpTestSupport() {}

    /** Console signing key (public half in consoleKeyDir) and gateway forward-signing key (private half in signKeyDir). */
    public record TestingKeys(Path consoleKeyDir, Path signKeyDir, RSAPrivateKey consolePrivateKey, RSAPublicKey signPublicKey)
    {
        /** A console service-account token with every claim the console sets; callers adjust it before signing. */
        public JWTCreator.Builder consoleToken(String account)
        {
            Instant now = Instant.now();
            return JWT.create()
                    .withKeyId(CONSOLE_KID)
                    .withIssuer("uqp-console")
                    .withAudience("uqp-gateway")
                    .withSubject(account)
                    .withJWTId(UUID.randomUUID().toString())
                    .withIssuedAt(Date.from(now))
                    .withExpiresAt(Date.from(now.plusSeconds(300)));
        }

        public String sign(JWTCreator.Builder token)
        {
            return token.sign(Algorithm.RSA256(null, consolePrivateKey));
        }

        public String consoleAdminToken()
        {
            return sign(consoleToken("svc_uqp_console").withClaim("workload", "CONSOLE").withClaim("level", "trusted"));
        }
    }

    public static TestingKeys createKeys(Path dir)
            throws Exception
    {
        KeyPair console = rsaKeyPair();
        KeyPair sign = rsaKeyPair();
        Path consoleKeyDir = Files.createDirectories(dir.resolve("console-keys"));
        Path signKeyDir = Files.createDirectories(dir.resolve("sign"));
        writePem(consoleKeyDir.resolve(CONSOLE_KID + ".pem"), "PUBLIC KEY", console.getPublic().getEncoded());
        writePem(signKeyDir.resolve(SIGN_KID + ".key"), "PRIVATE KEY", sign.getPrivate().getEncoded());
        return new TestingKeys(consoleKeyDir, signKeyDir, (RSAPrivateKey) console.getPrivate(), (RSAPublicKey) sign.getPublic());
    }

    public static KeyPair rsaKeyPair()
            throws Exception
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /**
     * Writes an RSA key in PKCS#1 form ("RSA PRIVATE KEY" or "RSA PUBLIC KEY"), as OpenSSL 1.x and many CAs issue it.
     */
    public static void writePkcs1Pem(Path file, Key key)
            throws Exception
    {
        if (key instanceof PrivateKey) {
            writePem(file, "RSA PRIVATE KEY", PrivateKeyInfo.getInstance(key.getEncoded()).parsePrivateKey().toASN1Primitive().getEncoded(ASN1Encoding.DER));
        }
        else {
            writePem(file, "RSA PUBLIC KEY", SubjectPublicKeyInfo.getInstance(key.getEncoded()).parsePublicKey().getEncoded(ASN1Encoding.DER));
        }
    }

    private static void writePem(Path file, String type, byte[] der)
            throws Exception
    {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        Files.writeString(file, "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n", StandardCharsets.US_ASCII);
    }

    public static HttpServletRequest request(String method, String path, String remoteAddr, Map<String, String> headers)
    {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getRequestURI()).thenReturn(path);
        when(request.getRemoteAddr()).thenReturn(remoteAddr);
        headers.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
        return request;
    }

    public static Map<String, String> bearer(String token)
    {
        return Map.of("Authorization", "Bearer " + token);
    }

    public static ServiceAccountMeta serviceAccount(String account, String workload, boolean active)
    {
        return new ServiceAccountMeta(account, "public", "APP", account, "D1", List.of("D0", "D1"), workload, active);
    }

    /** A snapshot mock holding only what authentication reads, so it does not depend on the record's full shape. */
    public static AnalyticSnapshot analyticSnapshot(
            Map<String, ServiceAccountMeta> accounts,
            Set<String> revokedJtis,
            Map<String, String> tokenLevels,
            Map<String, Instant> personRevokedBefore,
            List<String> allowedNetworks)
    {
        AnalyticSnapshot snapshot = mock(AnalyticSnapshot.class);
        when(snapshot.serviceAccounts()).thenReturn(accounts);
        when(snapshot.revokedJtis()).thenReturn(revokedJtis);
        when(snapshot.tokenLevelsByJti()).thenReturn(tokenLevels);
        when(snapshot.personRevokedBefore()).thenReturn(personRevokedBefore);
        when(snapshot.allowedNetworksAnalytic()).thenReturn(allowedNetworks);
        return snapshot;
    }

    public static final class RecordingAuditPublisher
            implements AuditPublisher
    {
        private final List<Map<String, Object>> records = new CopyOnWriteArrayList<>();

        @Override
        public void publish(String topic, String key, Map<String, Object> payload)
        {
            records.add(payload);
        }

        public List<Map<String, Object>> records()
        {
            return records;
        }

        public List<Map<String, Object>> records(String recordType)
        {
            return records.stream().filter(r -> recordType.equals(r.get("recordType"))).toList();
        }
    }
}
