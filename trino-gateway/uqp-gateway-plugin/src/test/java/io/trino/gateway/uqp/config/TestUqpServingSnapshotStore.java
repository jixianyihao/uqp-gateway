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

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore.Source;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static io.trino.gateway.uqp.config.TestServingSnapshotParser.CONSOLE_SNAPSHOT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * gw-auth-serving F05 and F08, meter-parser-cli-deploy F17, C1 and C2: the website entry's configuration store.
 */
class TestUqpServingSnapshotStore
{
    private static final String SEED = CONSOLE_SNAPSHOT.replace("live-0123456789abcdef", "seed-v2");

    // Two platform roots, as while the CA rotates; the console's certificate is signed by the second
    private static KeyPair oldRootKeys;
    private static X509Certificate oldRoot;
    private static KeyPair newRootKeys;
    private static X509Certificate newRoot;
    private static KeyPair consoleKeys;
    private static X509Certificate consoleCertificate;

    @TempDir
    Path dir;

    private HttpsServer console;
    private final AtomicReference<Answer> answer = new AtomicReference<>(new Answer(200, CONSOLE_SNAPSHOT, "\"e1\""));
    private final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();
    private UqpServingSnapshotStore store;

    private record Answer(int status, String body, String etag) {}

    @BeforeAll
    static void createCertificates()
            throws Exception
    {
        oldRootKeys = rsa();
        oldRoot = certificate("CN=uqp-platform-ca-old", oldRootKeys, "CN=uqp-platform-ca-old", oldRootKeys.getPrivate(), true, null);
        newRootKeys = rsa();
        newRoot = certificate("CN=uqp-platform-ca", newRootKeys, "CN=uqp-platform-ca", newRootKeys.getPrivate(), true, null);
        consoleKeys = rsa();
        consoleCertificate = certificate("CN=uqp-console", consoleKeys, "CN=uqp-platform-ca", newRootKeys.getPrivate(), false,
                new GeneralNames(new GeneralName[] {new GeneralName(GeneralName.dNSName, "localhost"), new GeneralName(GeneralName.iPAddress, "127.0.0.1")}));
    }

    @BeforeEach
    void startConsole()
            throws Exception
    {
        console = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        console.setHttpsConfigurator(new HttpsConfigurator(serverContext()));
        console.createContext("/internal/v1/serving/snapshot", exchange -> {
            try {
                requests.add(Map.of(
                        "Authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")),
                        "If-None-Match", String.valueOf(exchange.getRequestHeaders().getFirst("If-None-Match"))));
                Answer a = answer.get();
                if (a.etag() != null) {
                    exchange.getResponseHeaders().add("ETag", a.etag());
                }
                if (a.status() == 304) {
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                byte[] body = a.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(a.status(), body.length);
                exchange.getResponseBody().write(body);
            }
            finally {
                exchange.close();
            }
        });
        console.start();
        Files.writeString(dir.resolve("token"), "serving-token-1\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("ca.crt"), pem(oldRoot) + pem(newRoot), StandardCharsets.US_ASCII);
    }

    @AfterEach
    void stop()
    {
        if (store != null) {
            store.stop();
        }
        console.stop(0);
    }

    @Test
    void aBrokenConsoleAnswerIsNeitherUsedNorCachedAndTheLastGoodOneStays()
            throws Exception
    {
        writeSeed(SEED);
        store = store(consoleUrl(), "console");
        store.loadLocalCopy();
        assertThat(store.getSnapshot().version()).isEqualTo("seed-v2");
        assertThat(store.getSource()).contains(Source.SEED);

        // F05: a null body, a missing part and a broken document are refused; the seed stays and the cache is not written
        for (String broken : List.of("null", CONSOLE_SNAPSHOT.replace("\"serviceAccounts\"", "\"accounts\""), "{\"version\": \"x\"")) {
            answer.set(new Answer(200, broken, "\"broken\""));
            store.refreshQuietly();
            assertThat(store.getSnapshot().version()).isEqualTo("seed-v2");
            assertThat(store.isLoaded()).isTrue();
        }
        assertThat(store.getReloadFailures()).isEqualTo(3);
        assertThat(cacheFile()).doesNotExist();

        // A good answer is used and kept on the volume, byte for byte
        answer.set(new Answer(200, CONSOLE_SNAPSHOT, "\"e1\""));
        store.refreshQuietly();
        assertThat(store.getSnapshot().version()).isEqualTo("live-0123456789abcdef");
        assertThat(store.getSource()).contains(Source.CONSOLE);
        assertThat(Files.readString(cacheFile())).isEqualTo(CONSOLE_SNAPSHOT);
        // The broken answers' ETag was not remembered: the first good pull was unconditional
        assertThat(requests.getLast()).containsEntry("If-None-Match", "null");

        // A 304 confirms the running instance only. A restart reports the last complete write.
        FileTime lastWrite = FileTime.fromMillis(System.currentTimeMillis() - 3_600_000);
        Files.setLastModifiedTime(cacheFile(), lastWrite);
        answer.set(new Answer(304, "", "\"e1\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "\"e1\"");
        assertThat(store.getSnapshot().version()).isEqualTo("live-0123456789abcdef");
        assertThat(store.getSnapshotAgeSeconds()).isBetween(0L, 5L);
        assertThat(Files.getLastModifiedTime(cacheFile())).isEqualTo(lastWrite);
        UqpServingSnapshotStore restarted = store("", "console");
        restarted.loadLocalCopy();
        assertThat(restarted.getSource()).contains(Source.CACHE);
        assertThat(restarted.getSnapshotAgeSeconds()).isBetween(3595L, 3660L);
    }

    @Test
    void aFailedAtomicReplaceForcesAFullDownloadAndRepairsTheCache()
            throws Exception
    {
        store = store(consoleUrl(), "console");
        store.refreshQuietly();
        Path cache = cacheFile();
        Path previous = dir.resolve("last-good.json");
        Files.move(cache, previous);
        // A nonempty directory makes the rename fail even when the tests run as root.
        Files.createDirectory(cache);
        Path blocker = Files.createFile(cache.resolve("occupied"));
        Path otherWriter = Files.writeString(cache.resolveSibling(cache.getFileName() + ".tmp"), "other writer");

        String newer = CONSOLE_SNAPSHOT.replace("live-0123456789abcdef", "live-2");
        answer.set(new Answer(200, newer, "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "\"e1\"");
        assertThat(store.getSnapshot().version()).isEqualTo("live-2");
        assertThat(store.getReloadFailures()).isEqualTo(1);
        assertThat(Files.readString(otherWriter)).isEqualTo("other writer");
        try (var entries = Files.list(cache.getParent())) {
            assertThat(entries.toList()).containsExactlyInAnyOrder(cache, otherWriter);
        }

        Files.delete(blocker);
        Files.delete(cache);
        Files.move(previous, cache);
        answer.set(new Answer(304, "", "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "null");
        assertThat(store.getReloadFailures()).isEqualTo(2);
        assertThat(Files.readString(cache)).isEqualTo(CONSOLE_SNAPSHOT);

        answer.set(new Answer(200, newer, "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "null");
        assertThat(Files.readString(cache)).isEqualTo(newer);
        answer.set(new Answer(304, "", "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "\"e2\"");
        assertThat(store.getReloadFailures()).isEqualTo(2);

        UqpServingSnapshotStore restarted = store("", "console");
        restarted.loadLocalCopy();
        assertThat(restarted.getSource()).contains(Source.CACHE);
        assertThat(restarted.getSnapshot().version()).isEqualTo("live-2");
    }

    @Test
    void a304CannotRenewAnotherReplicasCacheOrConfirmAMismatchedEtag()
            throws Exception
    {
        store = store(consoleUrl(), "console");
        store.refreshQuietly();
        UqpServingSnapshotStore other = store(consoleUrl(), "console");
        String newer = CONSOLE_SNAPSHOT.replace("live-0123456789abcdef", "live-2");
        answer.set(new Answer(200, newer, "\"e2\""));
        other.refreshQuietly();
        FileTime lastWrite = FileTime.fromMillis(System.currentTimeMillis() - 3_600_000);
        Files.setLastModifiedTime(cacheFile(), lastWrite);

        answer.set(new Answer(304, "", "\"e1\""));
        store.refreshQuietly();
        assertThat(store.getReloadFailures()).isZero();
        assertThat(Files.readString(cacheFile())).isEqualTo(newer);
        assertThat(Files.getLastModifiedTime(cacheFile())).isEqualTo(lastWrite);

        answer.set(new Answer(304, "", "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "\"e1\"");
        assertThat(store.getReloadFailures()).isEqualTo(1);
        answer.set(new Answer(200, newer, "\"e2\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("If-None-Match", "null");
        assertThat(store.getSnapshot().version()).isEqualTo("live-2");
    }

    @Test
    void aRestartWhileTheConsoleIsDownUsesTheCacheOnTheVolumeNotTheSeed()
            throws Exception
    {
        // F08 / F17: the seed may still list revoked tokens and old grants
        writeSeed(SEED);
        Files.createDirectories(cacheFile().getParent());
        Files.writeString(cacheFile(), CONSOLE_SNAPSHOT.replace("live-0123456789abcdef", "live-7"), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(cacheFile(), FileTime.from(Instant.now().minusSeconds(600)));

        store = store("https://127.0.0.1:" + closedPort() + "/internal/v1/serving/snapshot", "console");
        store.start();
        assertThat(store.isLoaded()).isTrue();
        assertThat(store.getSource()).contains(Source.CACHE);
        assertThat(store.getSnapshot().version()).isEqualTo("live-7");
        // The age is the cache's, not "just loaded", so a stale configuration still raises the alert
        assertThat(store.getSnapshotAgeSeconds()).isBetween(595L, 660L);
        assertThat(store.getReloadFailures()).isPositive();
    }

    @Test
    void anUnusableCacheFallsBackToTheSeedAndNothingAtAllIsNotReady()
            throws Exception
    {
        writeSeed(SEED);
        Files.createDirectories(cacheFile().getParent());
        Files.writeString(cacheFile(), "{\"version\": \"truncated\"", StandardCharsets.UTF_8);
        UqpServingSnapshotStore seeded = store("", "console");
        seeded.loadLocalCopy();
        assertThat(seeded.getSource()).contains(Source.SEED);
        assertThat(seeded.getSnapshot().version()).isEqualTo("seed-v2");

        Files.delete(dir.resolve("seed.json"));
        Files.delete(cacheFile());
        store = store("https://127.0.0.1:" + closedPort() + "/internal/v1/serving/snapshot", "console");
        store.loadLocalCopy();
        store.refreshQuietly();
        assertThat(store.isLoaded()).isFalse();
        assertThat(store.getSnapshot().serviceAccounts()).isEmpty();
        assertThat(store.getSnapshotAgeSeconds()).isEqualTo(-1);
    }

    @Test
    void theConsoleIsReadOverHttpsWithTheCaBundleAndTheServingToken()
            throws Exception
    {
        // C1: the bundle holds two roots; the console's certificate is signed by the second one
        store = store(consoleUrl(), "console");
        store.refreshQuietly();
        assertThat(store.getSource()).contains(Source.CONSOLE);
        // C2: the serving gateway's own token
        assertThat(requests.getLast()).containsEntry("Authorization", "Bearer serving-token-1");

        // A rotated token is used on the next pull, without a restart
        Files.writeString(dir.resolve("token"), "serving-token-2", StandardCharsets.UTF_8);
        answer.set(new Answer(304, "", "\"e1\""));
        store.refreshQuietly();
        assertThat(requests.getLast()).containsEntry("Authorization", "Bearer serving-token-2");

        // A CA bundle without the console's issuer trusts nothing there
        Files.writeString(dir.resolve("old-only.crt"), pem(oldRoot), StandardCharsets.US_ASCII);
        UqpServingSnapshotStore untrusting = new UqpServingSnapshotStore(config(consoleUrl(), "console"), dir.resolve("old-only.crt"));
        int before = requests.size();
        untrusting.refreshQuietly();
        assertThat(untrusting.isLoaded()).isFalse();
        assertThat(untrusting.getReloadFailures()).isEqualTo(1);
        assertThat(requests).hasSize(before);
    }

    @Test
    void theRefreshNeverThrows()
    {
        // F05: an exception in the old catch block cancelled the 30 s schedule for good
        store = store("not a url", "console");
        store.refreshQuietly();
        store = store(consoleUrl(), "console");
        answer.set(new Answer(500, "boom", null));
        store.refreshQuietly();
        answer.set(new Answer(200, "null", null));
        store.refreshQuietly();
        assertThat(store.getReloadFailures()).isEqualTo(2);
        answer.set(new Answer(200, CONSOLE_SNAPSHOT, null));
        store.refreshQuietly();
        assertThat(store.isLoaded()).isTrue();
    }

    @Test
    void fileModeRereadsTheConfigMap()
            throws Exception
    {
        writeSeed(SEED);
        store = store(consoleUrl(), "file");
        store.loadLocalCopy();
        assertThat(store.getSource()).contains(Source.FILE);
        assertThat(store.getSnapshot().version()).isEqualTo("seed-v2");

        writeSeed(SEED.replace("seed-v2", "seed-v3"));
        store.refreshQuietly();
        assertThat(store.getSnapshot().version()).isEqualTo("seed-v3");
        writeSeed("{}");
        store.refreshQuietly();
        assertThat(store.getSnapshot().version()).isEqualTo("seed-v3");
        assertThat(store.getReloadFailures()).isEqualTo(1);
        // The console is not asked in file mode, and no cache is written
        assertThat(requests).isEmpty();
        assertThat(cacheFile()).doesNotExist();
    }

    @Test
    void theAgeComesFromTheSourceAndProblemsAreCounted()
            throws Exception
    {
        writeSeed(SEED.replace("\"guardRules\": {", "\"guardRules\": {\"77\": {\"maxRunTimeSec\": 0},"));
        Files.setLastModifiedTime(dir.resolve("seed.json"), FileTime.from(Instant.now().minus(Duration.ofMinutes(20))));
        store = store("", "console");
        store.loadLocalCopy();
        assertThat(store.getSnapshotAgeSeconds()).isBetween(1195L, 1260L);
        assertThat(store.getSnapshotProblems()).isEqualTo(1);
        assertThat(store.getSnapshot().guardRules()).doesNotContainKey("77");
    }

    private UqpServingSnapshotStore store(String url, String source)
    {
        return new UqpServingSnapshotStore(config(url, source), dir.resolve("ca.crt"));
    }

    private UqpConfig config(String url, String source)
    {
        return UqpConfig.fromProperties(Map.of(
                "uqp.mode", "serving",
                "uqp.serving.snapshot-source", source,
                "uqp.serving.snapshot-url", url,
                "uqp.serving.snapshot-cache-file", cacheFile().toString(),
                "uqp.serving.snapshot-fallback-file", dir.resolve("seed.json").toString(),
                "uqp.serving.internal-token-file", dir.resolve("token").toString()));
    }

    private Path cacheFile()
    {
        return dir.resolve("cache").resolve("serving-snapshot.json");
    }

    private void writeSeed(String json)
            throws Exception
    {
        Files.writeString(dir.resolve("seed.json"), json, StandardCharsets.UTF_8);
    }

    private String consoleUrl()
    {
        return "https://127.0.0.1:" + console.getAddress().getPort() + "/internal/v1/serving/snapshot";
    }

    private static int closedPort()
            throws Exception
    {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static SSLContext serverContext()
            throws Exception
    {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("console", consoleKeys.getPrivate(), "pw".toCharArray(), new Certificate[] {consoleCertificate, newRoot});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, "pw".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }

    private static KeyPair rsa()
            throws Exception
    {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static X509Certificate certificate(String subject, KeyPair keys, String issuer, PrivateKey issuerKey, boolean ca, GeneralNames names)
            throws Exception
    {
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                new X500Name(issuer),
                BigInteger.valueOf(now.toEpochMilli()).add(BigInteger.valueOf(subject.hashCode() & 0xffff)),
                Date.from(now.minus(Duration.ofDays(1))),
                Date.from(now.plus(Duration.ofDays(30))),
                new X500Name(subject),
                keys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        if (names != null) {
            builder.addExtension(Extension.subjectAlternativeName, false, names);
        }
        return new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(issuerKey)));
    }

    private static String pem(X509Certificate certificate)
            throws Exception
    {
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(certificate.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }
}
