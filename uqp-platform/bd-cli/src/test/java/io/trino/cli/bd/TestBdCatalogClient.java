package io.trino.cli.bd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.cli.ClientOptions;
import io.trino.client.uri.TrinoUri;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBdCatalogClient
{
    @TempDir
    Path temp;

    @BeforeEach
    void home()
            throws Exception
    {
        BdEnv.override(Map.of(BdEnv.HOME, temp.toString(), BdEnv.CA_FILE, TestCerts.rotationBundle().toString()));
    }

    @AfterEach
    void restore()
    {
        BdEnv.override(null);
    }

    @Test
    void parsesTheGatewayArrayAndTheOlderObjectForm()
            throws Exception
    {
        List<BdCatalogClient.Entry> entries = BdCatalogClient.parse(FakeGateway.CATALOGS);
        assertThat(entries).extracting(e -> e.cid + "/" + e.catalog + "/" + e.engine + "/" + e.dialect)
                .containsExactly("10/tpch/TRINO/trino", "10/memory/TRINO/trino", "48/c48/MYSQL/mysql", "30/spark_default/SPARK/spark");
        List<BdCatalogClient.Entry> older = BdCatalogClient.parse("{\"datasources\":[{\"cid\":\"48\",\"name\":\"biz\",\"engine\":\"MYSQL\",\"catalogs\":[\"c48\"]}]}");
        assertThat(older).singleElement().satisfies(e -> {
            assertThat(e.catalog).isEqualTo("c48");
            assertThat(e.dialect).isEqualTo("mysql");
        });
    }

    @Test
    void catalogDirectoryIsIsolatedAcrossColdWarmAndOfflineGateways()
            throws Exception
    {
        TrinoUri firstUri;
        TrinoUri secondUri;
        try (FakeGateway first = new FakeGateway(); FakeGateway second = new FakeGateway()) {
            firstUri = uri(first);
            secondUri = uri(second);
            assertThat(BdCatalogClient.catalogFor("10", () -> firstUri)).isEqualTo("tpch");
            assertThat(BdCatalogClient.cidOf(secondUri, Optional.of("memory"))).isEmpty();
            assertThat(BdCatalogClient.engineOf(secondUri, "48")).isEmpty();

            // A cold second gateway cannot borrow the warm first gateway's directory, even on failure.
            second.catalogsBody = "{}";
            assertThat(BdCatalogClient.catalogFor("10", () -> secondUri)).isEqualTo("c10");
            second.catalogsBody = "[{\"cid\":\"10\",\"catalog\":\"iceberg\",\"engine\":\"TRINO\"},"
                    + "{\"cid\":\"48\",\"catalog\":\"reporting\",\"engine\":\"DORIS\"}]";
            assertThat(BdCatalogClient.catalogFor("10", () -> secondUri)).isEqualTo("iceberg");

            assertThat(BdCatalogClient.catalogFor("10", () -> firstUri)).isEqualTo("tpch");
            assertThat(BdCatalogClient.catalogFor("48", () -> firstUri)).isEqualTo("c48");
            assertThat(BdCatalogClient.catalogFor("30", () -> firstUri)).isEqualTo("c30");
            assertThat(BdCatalogClient.catalogFor("10", () -> secondUri)).isEqualTo("iceberg");
            assertThat(BdCatalogClient.cidOf(firstUri, Optional.of("memory"))).contains("10");
            assertThat(BdCatalogClient.cidOf(secondUri, Optional.of("memory"))).isEmpty();
            assertThat(BdCatalogClient.engineOf(firstUri, "48")).contains("MYSQL");
            assertThat(BdCatalogClient.engineOf(secondUri, "48")).contains("DORIS");
            assertThat(first.calls("GET")).hasSize(1);
            assertThat(second.calls("GET")).hasSize(2);
        }
        // Both listeners are closed. Each lookup may fall back only to that origin's stale directory.
        expireDirectory(firstUri);
        expireDirectory(secondUri);
        assertThat(BdCatalogClient.catalogFor("10", () -> firstUri)).isEqualTo("tpch");
        assertThat(BdCatalogClient.catalogFor("10", () -> secondUri)).isEqualTo("iceberg");
        assertThat(BdCatalogClient.catalogFor("501", () -> firstUri)).isEqualTo("c501");
    }

    @Test
    void legacyReplayUsesTheCurrentGatewayAndExactTargetsNeedNoDirectory()
            throws Exception
    {
        try (FakeGateway gateway = new FakeGateway()) {
            gateway.catalogsBody = "[{\"cid\":\"31\",\"engine\":\"TRINO\",\"catalog\":\"iceberg\"}]";
            TrinoUri uri = uri(gateway);
            assertThat(BdCatalogClient.replayCatalog("31", null, () -> uri)).isEqualTo("iceberg");
            assertThat(BdCatalogClient.replayCatalog("c31", null, () -> uri)).isEqualTo("iceberg");
            assertThat(gateway.calls("GET")).hasSize(1);
        }
        Supplier<TrinoUri> offline = () -> { throw new AssertionError("unexpected directory lookup"); };
        assertThat(BdCatalogClient.replayCatalog("memory", null, offline)).isEqualTo("memory");
        assertThat(BdCatalogClient.replayCatalog("31", "memory", offline)).isEqualTo("memory");
    }

    @Test
    void ignoresUnscopedFilesAndUnknownGatewayOrigins()
            throws Exception
    {
        Files.writeString(temp.resolve("catalogs.json"), "{\"fetchedAt\":" + System.currentTimeMillis()
                + ",\"entries\":" + FakeGateway.CATALOGS + "}");
        try (FakeGateway gateway = new FakeGateway()) {
            TrinoUri uri = uri(gateway);
            assertThat(BdCatalogClient.cidOf(uri, Optional.of("memory"))).isEmpty();
            assertThat(BdCatalogClient.engineOf(uri, "30")).isEmpty();
            gateway.catalogsBody = "[]";
            assertThat(BdCatalogClient.catalogFor("10", () -> uri)).isEqualTo("c10");
            assertThat(gateway.calls("GET")).hasSize(1);

            gateway.catalogsBody = FakeGateway.CATALOGS;
            BdCatalogClient.fetch(uri);
            assertThat(BdCatalogClient.cidOf(uri, Optional.of("memory"))).contains("10");
            assertThat(BdCatalogClient.cidOf(null, Optional.of("memory"))).isEmpty();
            assertThat(BdCatalogClient.cidOf(null, Optional.of("c48"))).contains("48");
            assertThat(BdCatalogClient.cidOf(null, Optional.empty())).isEmpty();
            assertThat(BdCatalogClient.engineOf(null, "30")).isEmpty();
            assertThat(BdCatalogClient.catalogFor("10", () -> { throw new IllegalStateException("no gateway URI"); })).isEqualTo("c10");
        }
    }

    @Test
    void expiredMappingIsRevalidatedAndNeverUsedToGuessAgentReceipts()
            throws Exception
    {
        try (FakeGateway gateway = new FakeGateway()) {
            TrinoUri endpoint = uri(gateway);
            BdCatalogClient.fetch(endpoint);
            Path cache = BdCatalogClient.cacheFile(endpoint).orElseThrow();
            assertThat(cache.getFileName().toString()).doesNotContain("local-directory-reader");
            assertThat(Files.readString(cache)).doesNotContain("local-directory-reader");
            expireDirectory(endpoint);
            gateway.catalogsBody = "{}";
            assertThat(BdCatalogClient.resolve(endpoint, "memory")).isEmpty();
            gateway.catalogsBody = """
                    [{"cid":"29","catalog":"MEMORY","engine":"TRINO"}]
                    """;
            assertThat(BdCatalogClient.resolve(endpoint, "memory")).get().extracting(entry -> entry.cid).isEqualTo("29");
            assertThat(gateway.calls("GET")).hasSize(3);
        }
    }

    @Test
    void normalizesTheOriginBeforeScopingTheDirectory()
    {
        String secure = BdCatalogClient.origin(URI.create("https://analytics.example"));
        assertThat(BdCatalogClient.origin(URI.create("HTTPS://ANALYTICS.EXAMPLE:443/catalog/schema?source=cli"))).isEqualTo(secure);
        assertThat(BdCatalogClient.origin(URI.create("https://analytics.example:8443"))).isNotEqualTo(secure);
        assertThat(BdCatalogClient.origin(URI.create("https://other.example"))).isNotEqualTo(secure);
        String plain = BdCatalogClient.origin(URI.create("http://analytics.example"));
        assertThat(BdCatalogClient.origin(URI.create("http://ANALYTICS.EXAMPLE:80/"))).isEqualTo(plain);
        assertThat(plain).isNotEqualTo(secure);
    }

    @Test
    void readBodyAndFetchCapResponseSize()
            throws Exception
    {
        byte[] exact = "abcd".getBytes(StandardCharsets.UTF_8);
        assertThat(BdCatalogClient.readBody(new ByteArrayInputStream(exact), exact.length, 4)).isEqualTo("abcd");
        assertThatThrownBy(() -> BdCatalogClient.readBody(new ByteArrayInputStream(exact), 5, 4))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("过大");
        assertThatThrownBy(() -> BdCatalogClient.readBody(new ByteArrayInputStream("abcde".getBytes(StandardCharsets.UTF_8)), -1, 4))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("过大");

        try (FakeGateway gateway = new FakeGateway()) {
            gateway.catalogsBody = "[" + " ".repeat(BdCatalogClient.MAX_RESPONSE_BYTES + 16) + "]";
            assertThatThrownBy(() -> BdCatalogClient.fetch(uri(gateway)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("过大");
        }
    }

    private static TrinoUri uri(FakeGateway gateway)
    {
        ClientOptions options = BdCli.clientOptions(List.of("--server", gateway.url(), "--access-token", "local-directory-reader"));
        BdCli.connectionDefaults(options);
        return options.getTrinoUri();
    }

    private static void expireDirectory(TrinoUri uri)
            throws Exception
    {
        Path cache = BdCatalogClient.cacheFile(uri).orElseThrow();
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode directory = (ObjectNode) mapper.readTree(Files.readString(cache));
        directory.put("fetchedAt", 1);
        Files.writeString(cache, mapper.writeValueAsString(directory));
    }
}
