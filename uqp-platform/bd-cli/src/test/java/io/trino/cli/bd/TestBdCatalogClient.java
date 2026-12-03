package io.trino.cli.bd;

import io.trino.client.uri.TrinoUri;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class TestBdCatalogClient
{
    @TempDir
    Path temp;

    @BeforeEach
    void home()
    {
        BdEnv.override(Map.of(BdEnv.HOME, temp.toString()));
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
    void cidMapsToCPrefixedCatalogOrToTheTrinoDatasourcesOwnCatalog()
            throws Exception
    {
        AtomicInteger lookups = new AtomicInteger();
        Supplier<TrinoUri> unreachable = () -> {
            lookups.incrementAndGet();
            throw new IllegalStateException("gateway down");
        };
        // gateway down and no cache: a number becomes c<cid>, a name stays as it is
        assertThat(BdCatalogClient.catalogFor("10", unreachable)).isEqualTo("c10");
        assertThat(BdCatalogClient.catalogFor("tpch", unreachable)).isEqualTo("tpch");
        assertThat(lookups.get()).isEqualTo(1);

        Files.writeString(temp.resolve("catalogs.json"), "{\"fetchedAt\":" + System.currentTimeMillis() + ",\"entries\":" + FakeGateway.CATALOGS + "}");
        assertThat(BdCatalogClient.catalogFor("10", unreachable)).isEqualTo("tpch");
        assertThat(BdCatalogClient.catalogFor("48", unreachable)).isEqualTo("c48");
        assertThat(BdCatalogClient.catalogFor("30", unreachable)).isEqualTo("c30");
        assertThat(lookups.get()).as("a fresh cache answers without the gateway").isEqualTo(1);

        // unknown cid: asked once more; a stale cache still answers when the gateway is down
        assertThat(BdCatalogClient.catalogFor("501", unreachable)).isEqualTo("c501");
        assertThat(lookups.get()).isEqualTo(2);
        Files.writeString(temp.resolve("catalogs.json"), "{\"fetchedAt\":1,\"entries\":" + FakeGateway.CATALOGS + "}");
        assertThat(BdCatalogClient.catalogFor("10", unreachable)).isEqualTo("tpch");
        assertThat(lookups.get()).isEqualTo(3);
    }

    @Test
    void sessionCatalogNamesItsDatasource()
            throws Exception
    {
        Files.writeString(temp.resolve("catalogs.json"), "{\"fetchedAt\":1,\"entries\":" + FakeGateway.CATALOGS + "}");
        assertThat(BdCatalogClient.cidOf(Optional.of("c48"))).contains("48");
        assertThat(BdCatalogClient.cidOf(Optional.of("memory"))).contains("10");
        assertThat(BdCatalogClient.cidOf(Optional.of("unknown"))).isEmpty();
        assertThat(BdCatalogClient.cidOf(Optional.empty())).isEmpty();
        assertThat(BdCatalogClient.engineOf("30")).contains("SPARK");
    }
}
