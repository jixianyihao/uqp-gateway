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
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.server.HttpServer;
import io.airlift.http.server.HttpServerInfo;
import io.trino.gateway.baseapp.BaseApp;
import io.trino.gateway.ha.HaGatewayLauncher;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import io.trino.gateway.ha.router.QueryHistoryManager;
import io.trino.gateway.ha.security.ProxyRequestAuthenticator;
import io.trino.gateway.proxyserver.extension.NoopDataStoreComponents.NoopQueryHistoryManager;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor;
import io.trino.gateway.uqp.api.UqpProxyInterceptor;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.trino.gateway.uqp.UqpTestSupport.createKeys;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLD 9.2 F1 and F2 with the real modules: the website gateway starts with no config database and the module's own
 * forward signer and interceptor in place of upstream's. A website query travels the Trino protocol through the
 * real proxy, straight to the data source's Trino cluster, and its pages come back through any gateway pod.
 */
class TestServingGatewayBoot
{
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String QUERY_ID = "20261201_101500_00001_k3x9q";

    @TempDir
    Path dir;

    // What the fake Trino coordinator received: method, path and headers
    private record Received(String method, String path, Map<String, List<String>> headers) {}

    @Test
    void servingGatewayRunsWebsiteQueriesOnTheTrinoProtocolWithoutADatabase()
            throws Exception
    {
        UqpTestSupport.TestingKeys keys = createKeys(dir);
        List<Received> received = new CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer trino = fakeTrino(received);
        Path seed = writeSeed(trino.getAddress().getPort(), closedPort());
        Injector injector = startGateway(config(keys, seed));
        try {
            // F1: no Flyway, no JDBC
            assertThat(injector.getInstance(QueryHistoryManager.class)).isInstanceOf(NoopQueryHistoryManager.class);
            assertThat(injector.getInstance(Key.get(new TypeLiteral<Optional<Jdbi>>() {}))).isEmpty();
            // F2: the module's signer and interceptor replace upstream's defaults; plain HTTPS clients need no certificate
            assertThat(injector.getInstance(ProxyRequestAuthenticator.class)).isInstanceOf(UqpForwardJwtSigner.class);
            assertThat(injector.getInstance(ProxyRequestInterceptor.class)).isInstanceOf(UqpProxyInterceptor.class);
            assertThat(injector.getInstance(HttpServer.ClientCertificate.class)).isEqualTo(HttpServer.ClientCertificate.NONE);
            // HLD 7: no Redis on the website entry, so its queries never hold a slot or a tenant quota
            assertThat(injector.getInstance(RedisQuotaManager.class)).isNull();

            URI base = injector.getInstance(HttpServerInfo.class).getHttpUri();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> ready = send(client, HttpRequest.newBuilder(base.resolve("/uqp/readyz")).GET());
            assertThat(ready.statusCode()).as(ready.body()).isEqualTo(200);
            assertThat(ready.body()).contains("\"snapshotVersion\":\"seed-test\"").contains("\"snapshotSource\":\"FILE\"");

            // LLD 2.1: the version probe is answered without any backend
            HttpResponse<String> info = send(client, HttpRequest.newBuilder(base.resolve("/v1/info")).GET());
            assertThat(info.statusCode()).isEqualTo(200);
            assertThat(info.body()).contains("\"version\":\"484\"").contains("\"environment\":\"uqp_serving\"");

            // A website query on the Trino protocol
            String token = keys.sign(keys.consoleToken("svc_web").withClaim("workload", "SERVING").withClaim("wl", "SERVING"));
            HttpResponse<String> submitted = send(client, HttpRequest.newBuilder(base.resolve("/v1/statement"))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Uqp-Data-Source", "10")
                    .header("X-Trino-Catalog", "tpch")
                    .header("X-Trino-Schema", "tiny")
                    .header("X-Trino-Client-Tags", "uqp.rg=rg_vip")
                    .POST(HttpRequest.BodyPublishers.ofString("SELECT count(*) FROM nation")));
            assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(200);
            String nextUri = MAPPER.readTree(submitted.body()).path("nextUri").asText();
            // The backend built the nextUri from the gateway's forwarded headers, so the client comes back through the gateway
            assertThat(nextUri).startsWith(base.toString().replaceAll("/$", "") + "/v1/statement/executing/" + QUERY_ID + "/");

            Received post = received.getFirst();
            assertThat(post.method()).isEqualTo("POST");
            DecodedJWT forwarded = verifyForwardJwt(keys, post);
            assertThat(forwarded.getSubject()).isEqualTo("svc_web");
            assertThat(header(post, "X-Trino-User")).isEqualTo("svc_web");
            assertThat(header(post, "X-Trino-Session")).isEqualTo("query_max_run_time=7s");
            assertThat(header(post, "X-Trino-Client-Tags")).isEqualTo("uqp.wl=SERVING,uqp.ds=10");
            assertThat(header(post, "X-Trino-Catalog")).isEqualTo("tpch");
            // The backend learns the caller's address only from the gateway's own view of the connection
            assertThat(headers(post, "X-Forwarded-For")).containsExactly(InetAddress.getByName(base.getHost()).getHostAddress());

            // The page is fetched through the gateway, from the data source's Trino cluster, as the gateway's own identity.
            // With two Trino clusters on the website and no query_history, the pod's own record of the query finds it.
            HttpResponse<String> page = send(client, HttpRequest.newBuilder(URI.create(nextUri)).header("Authorization", "Bearer " + token).GET());
            assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
            JsonNode last = MAPPER.readTree(page.body());
            assertThat(last.path("data").get(0).get(0).asInt()).isEqualTo(25);
            assertThat(last.has("nextUri")).isFalse();
            Received get = received.getLast();
            assertThat(get.method()).isEqualTo("GET");
            assertThat(verifyForwardJwt(keys, get).getSubject()).isEqualTo(UqpForwardJwtSigner.INTERNAL_SUBJECT);

            // A query the gateway never forwarded is not found (no fallback to some default backend)
            HttpResponse<String> unknown = send(client, HttpRequest.newBuilder(base.resolve("/v1/statement/executing/20261201_000000_00009_zzzzz/y0f3a9c/1")).GET());
            assertThat(unknown.statusCode()).isEqualTo(404);

            // An account the console disabled is refused at once
            String disabled = keys.sign(keys.consoleToken("svc_off").withClaim("workload", "SERVING").withClaim("wl", "SERVING"));
            HttpResponse<String> refused = send(client, HttpRequest.newBuilder(base.resolve("/v1/statement"))
                    .header("Authorization", "Bearer " + disabled).header("X-Uqp-Data-Source", "10").POST(HttpRequest.BodyPublishers.ofString("SELECT 1")));
            assertThat(refused.statusCode()).isEqualTo(401);
            assertThat(refused.body()).contains("REVOKED");

            // Read-only: a write is answered as a Trino query error, and nothing reaches the backend
            int before = received.size();
            HttpResponse<String> write = send(client, HttpRequest.newBuilder(base.resolve("/v1/statement"))
                    .header("Authorization", "Bearer " + token).header("X-Uqp-Data-Source", "10")
                    .POST(HttpRequest.BodyPublishers.ofString("INSERT INTO memory.s.t VALUES (1)")));
            assertThat(write.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(write.body()).path("error").path("message").asText()).startsWith("[READ_ONLY_MODE]");
            assertThat(received).hasSize(before);

            // The website's own JSON API is off by default
            HttpResponse<String> api = send(client, HttpRequest.newBuilder(base.resolve("/uqp/v1/query/sync"))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"cid\":\"10\",\"sql\":\"SELECT 1\"}")));
            assertThat(api.statusCode()).isEqualTo(403);
            assertThat(api.body()).contains("PATH_DENIED");

            // With http-server.process-forwarded=false Airlift refuses a client's forwarded headers outright
            HttpResponse<String> forged = send(client, HttpRequest.newBuilder(base.resolve("/v1/statement"))
                    .header("Authorization", "Bearer " + token).header("X-Uqp-Data-Source", "10").header("X-Forwarded-For", "6.6.6.6")
                    .POST(HttpRequest.BodyPublishers.ofString("SELECT 1")));
            assertThat(forged.statusCode()).isEqualTo(406);
            assertThat(received).hasSize(before);

            // Everything outside the allowlist stays closed
            assertThat(send(client, HttpRequest.newBuilder(base.resolve("/ui/")).GET()).statusCode()).isEqualTo(403);
            assertThat(send(client, HttpRequest.newBuilder(base.resolve("/gateway/backend/all")).GET()).statusCode()).isEqualTo(403);
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
            trino.stop(0);
        }
    }

    @Test
    void guardedSubmissionsReachOneCoordinatorAndCanBePagedByAFreshGateway()
            throws Exception
    {
        UqpTestSupport.TestingKeys keys = createKeys(dir);
        List<Received> received = new CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer trino = fakeTrino(received);
        try {
            int port = trino.getAddress().getPort();
            Path seed = writeSeed(port, closedPort());
            HaGatewayConfiguration config = config(keys, seed);
            config.getServerConfig().put("uqp.serving.trino-protocol.require-single-coordinator", "true");
            HttpClient client = HttpClient.newHttpClient();
            String token = keys.sign(keys.consoleToken("svc_web").withClaim("workload", "SERVING").withClaim("wl", "SERVING"));

            String nextPath;
            Injector first = startGateway(config);
            try {
                URI base = first.getInstance(HttpServerInfo.class).getHttpUri();
                HttpRequest.Builder submit = HttpRequest.newBuilder(base.resolve("/v1/statement"))
                        .header("Authorization", "Bearer " + token).header("X-Uqp-Data-Source", "10")
                        .POST(HttpRequest.BodyPublishers.ofString("SELECT 1"));
                HttpResponse<String> refused = send(client, submit);
                assertThat(refused.statusCode()).isEqualTo(200);
                JsonNode error = MAPPER.readTree(refused.body());
                assertThat(error.path("stats").path("state").asText()).isEqualTo("FAILED");
                assertThat(error.path("error").path("errorName").asText()).isEqualTo("NOT_SUPPORTED");
                assertThat(error.path("error").path("message").asText()).contains("MULTIPLE_SERVING_TRINO_COORDINATORS");
                assertThat(error.has("nextUri")).isFalse();
                assertThat(received).isEmpty();

                writeSeed(port, port);
                first.getInstance(UqpServingSnapshotStore.class).refreshQuietly();
                HttpResponse<String> accepted = send(client, submit);
                assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
                nextPath = URI.create(MAPPER.readTree(accepted.body()).get("nextUri").asText()).getRawPath();
                assertThat(received).extracting(Received::method).containsExactly("POST");
            }
            finally {
                first.getInstance(LifeCycleManager.class).stop();
            }

            Injector second = startGateway(config);
            try {
                URI freshGateway = second.getInstance(HttpServerInfo.class).getHttpUri();
                HttpResponse<String> page = send(client, HttpRequest.newBuilder(freshGateway.resolve(nextPath)).GET());
                assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
                assertThat(MAPPER.readTree(page.body()).path("data").get(0).get(0).asInt()).isEqualTo(25);
                assertThat(received).extracting(Received::method).containsExactly("POST", "GET");
            }
            finally {
                second.getInstance(LifeCycleManager.class).stop();
            }
        }
        finally {
            trino.stop(0);
        }
    }

    private Path writeSeed(int primaryPort, int otherPort)
            throws Exception
    {
        return Files.writeString(dir.resolve("seed.json"), """
                {"version": "seed-test", "allowedNetworks": ["0.0.0.0/0"],
                 "serviceAccounts": {"svc_web": {"status": "ACTIVE", "workload": "SERVING"},
                                     "svc_off": {"status": "DISABLED", "workload": "SERVING"}},
                 "revokedJtis": [], "adapterGroups": {},
                 "trinoBackends": {"trino-test": "http://127.0.0.1:%s", "trino-other": "http://127.0.0.1:%s"},
                 "datasources": {"10": {"engine": "TRINO", "adapterGroup": null, "trinoCluster": "trino-test", "catalogs": ["tpch", "memory"]},
                                 "11": {"engine": "TRINO", "adapterGroup": null, "trinoCluster": "trino-other", "catalogs": ["tpch"]}},
                 "servingGrants": {"svc_web": ["10"], "svc_off": ["10"]},
                 "guardRules": {"*": {"maxRunTimeSec": 7, "maxRows": null, "maxBytes": null, "maxConcurrencyPerInstance": 4}}}
                """.formatted(primaryPort, otherPort), StandardCharsets.UTF_8);
    }

    private HaGatewayConfiguration config(UqpTestSupport.TestingKeys keys, Path seed)
            throws Exception
    {
        Path hmacKey = Files.writeString(dir.resolve("hmac.key"), "test-hmac-key-0123456789abcdef", StandardCharsets.UTF_8);
        return new ObjectMapper(new YAMLFactory()).readValue("""
                serverConfig:
                  node.environment: test
                  http-server.http.port: 0
                  http-server.log.enabled: false
                  uqp.mode: serving
                  uqp.auth.service-token.key-dir: %s
                  uqp.forward-sign.key-dir: %s
                  uqp.serving.snapshot-source: file
                  uqp.serving.snapshot-fallback-file: %s
                  uqp.serving.snapshot-cache-file: %s
                  uqp.serving.query-id-hmac-key-file: %s
                clusterStatsConfiguration:
                  monitorType: NOOP
                modules:
                  - io.trino.gateway.uqp.UqpGatewayModule
                """.formatted(keys.consoleKeyDir(), keys.signKeyDir(), seed, dir.resolve("cache.json"), hmacKey), HaGatewayConfiguration.class);
    }

    private static Injector startGateway(HaGatewayConfiguration config)
            throws Exception
    {
        config.validate();
        return HaGatewayLauncher.bootstrap(BaseApp.addModules(config), config).doNotInitializeLogging().initialize();
    }

    // A Trino coordinator that answers one query in two pages, building its nextUri like Trino from X-Forwarded-*
    private static com.sun.net.httpserver.HttpServer fakeTrino(List<Received> received)
            throws Exception
    {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/statement", exchange -> {
            try {
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), Map.copyOf(exchange.getRequestHeaders())));
                exchange.getRequestBody().readAllBytes();
                String body;
                if ("POST".equals(exchange.getRequestMethod())) {
                    String proto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
                    String host = exchange.getRequestHeaders().getFirst("X-Forwarded-Host");
                    String port = exchange.getRequestHeaders().getFirst("X-Forwarded-Port");
                    body = MAPPER.writeValueAsString(Map.of(
                            "id", QUERY_ID,
                            "nextUri", proto + "://" + host + ":" + port + "/v1/statement/executing/" + QUERY_ID + "/y0f3a9c/1",
                            "stats", Map.of("state", "QUEUED")));
                }
                else {
                    body = MAPPER.writeValueAsString(Map.of(
                            "id", QUERY_ID,
                            "columns", List.of(Map.of("name", "_col0", "type", "bigint", "typeSignature", Map.of("rawType", "bigint", "arguments", List.of()))),
                            "data", List.of(List.of(25)),
                            "stats", Map.of("state", "FINISHED")));
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static int closedPort()
            throws Exception
    {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static DecodedJWT verifyForwardJwt(UqpTestSupport.TestingKeys keys, Received request)
    {
        String authorization = header(request, "Authorization");
        assertThat(authorization).startsWith("Bearer ");
        return JWT.require(Algorithm.RSA256(keys.signPublicKey(), null))
                .withIssuer("uqp-gateway")
                .withAudience("uqp-backend")
                .build()
                .verify(authorization.substring("Bearer ".length()));
    }

    private static String header(Received request, String name)
    {
        List<String> values = headers(request, name);
        return values.isEmpty() ? null : String.join(",", values);
    }

    private static List<String> headers(Received request, String name)
    {
        return request.headers().entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(name))
                .flatMap(e -> e.getValue().stream())
                .toList();
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request)
            throws Exception
    {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
