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
package io.trino.gateway.uqp.routing;

import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.OwnerRouteException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestHeadlessAdapterDiscovery
{
    private HttpServer readyPod;
    private boolean podStopped;
    private AdapterGroupMeta group;
    private final AtomicReference<CountDownLatch> dnsGate = new AtomicReference<>(new CountDownLatch(0));
    private final AtomicReference<Boolean> dnsFails = new AtomicReference<>(false);
    private HeadlessAdapterDiscovery discovery;
    private HeadlessAdapterDiscovery.Resolver resolver;
    private final AtomicReference<String> boot = new AtomicReference<>("ab".repeat(16));
    private final AtomicReference<Integer> readyStatus = new AtomicReference<>(200);

    @BeforeEach
    void setUp()
            throws Exception
    {
        readyPod = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        readyPod.createContext("/readyz", exchange -> {
            exchange.sendResponseHeaders(readyStatus.get(), -1);
            exchange.close();
        });
        readyPod.createContext("/livez", exchange -> {
            byte[] body = """
                    {"slug":"%s","group":"%s","usage":"%s","kind":"DB","bootId":"%s"}
                    """.formatted(group.groupSlug(), group.name(), group.entry(), boot.get()).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        readyPod.start();
        group = new AdapterGroupMeta("db-analytic-g1", "dbag1", "DB", "analytic", null, "db", "adapters.test",
                readyPod.getAddress().getPort(), SelectionStrategy.ROUND_ROBIN);
        resolver = host -> {
            try {
                // A slow DNS server, released by the test
                dnsGate.get().await(10, TimeUnit.SECONDS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (dnsFails.get()) {
                throw new UnknownHostException(host);
            }
            return new InetAddress[] {InetAddress.getLoopbackAddress()};
        };
        discovery = new HeadlessAdapterDiscovery(UqpConfig.fromProperties(Map.of()), null, null, resolver, Duration.ofMillis(200));
    }

    @AfterEach
    void tearDown()
    {
        discovery.stop();
        if (!podStopped) {
            readyPod.stop(0);
        }
    }

    @Test
    void anEmptyGroupAnswersAtOnceAndRefreshesInTheBackground()
            throws Exception
    {
        // No DNS lookup or probe on the request thread
        dnsGate.set(new CountDownLatch(1));
        long start = System.nanoTime();
        assertThat(discovery.selectHealthyInstance(group)).isEmpty();
        assertThat(discovery.selectHealthyInstance(group)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

        dnsGate.get().countDown();
        Optional<AdapterInstance> instance = awaitInstance();
        assertThat(instance).hasValueSatisfying(i -> assertThat(i.baseUrl()).isEqualTo("http://127.0.0.1:" + readyPod.getAddress().getPort()));
    }

    @Test
    void aGroupWhoseDnsKeepsFailingLosesItsInstances()
            throws Exception
    {
        discovery.refreshGroup(group);
        assertThat(discovery.selectHealthyInstance(group)).isPresent();

        dnsFails.set(true);
        discovery.refreshGroup(group);
        // A short failure keeps the last list
        assertThat(discovery.selectHealthyInstance(group)).isPresent();
        Thread.sleep(300);
        discovery.refreshGroup(group);
        assertThat(discovery.selectHealthyInstance(group)).isEmpty();
    }

    @Test
    void theWebsiteEntryFindsItsGroupsInTheServingSnapshotWithoutBlocking()
            throws Exception
    {
        // Serving entry: the website entry uses the same non-blocking selection, with groups from its snapshot
        AdapterGroupMeta servingGroup = new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null, "uqp-db-adapter-serving",
                "adapters.test", readyPod.getAddress().getPort(), SelectionStrategy.ROUND_ROBIN);
        UqpServingSnapshotStore store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(new ServingSnapshot("v1", List.of(), Map.of(), Set.of(), Map.of(servingGroup.name(), servingGroup),
                Map.of(), Map.of(), Map.of(), Map.of()));
        discovery.stop();
        dnsGate.set(new CountDownLatch(1));
        group = servingGroup;
        discovery = new HeadlessAdapterDiscovery(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")), null, store, resolver, Duration.ofSeconds(30));

        long start = System.nanoTime();
        assertThat(discovery.selectHealthyInstance(servingGroup)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        dnsGate.get().countDown();
        assertThat(awaitInstance()).isPresent();

        // Pages of an adapter query go to the pod its id names, for a group the snapshot lists
        assertThat(discovery.resolveDirectPodUrlByQueryId("20261201_000000_00001_dbsg1x2"))
                .contains("http://uqp-db-adapter-serving-2.adapters.test:" + readyPod.getAddress().getPort());
        assertThat(discovery.resolveDirectPodUrlByQueryId("20261201_000000_00001_otherx2")).isEmpty();
    }

    @Test
    void ownerIsScopedToTheEntryAndSurvivesDrainUntilTheOriginalProcessExits()
    {
        group = new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null, "db", "adapters.test",
                readyPod.getAddress().getPort(), SelectionStrategy.ROUND_ROBIN);
        AdapterGroupMeta otherEntry = new AdapterGroupMeta("other", "foreign", "DB", "analytic", null, "db", "adapters.test", group.port(), null);
        UqpServingSnapshotStore store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(new ServingSnapshot("v1", List.of(), Map.of(), Set.of(), Map.of(group.name(), group, otherEntry.name(), otherEntry),
                Map.of(), Map.of(), Map.of(), Map.of()));
        discovery.stop();
        HeadlessAdapterDiscovery.Resolver twoPods = _ -> new InetAddress[] {InetAddress.getLoopbackAddress(), InetAddress.getByName("127.0.0.2")};
        discovery = new HeadlessAdapterDiscovery(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")), null, store, twoPods, Duration.ofSeconds(30));
        String query = "20261201_000000_00001_uqpa" + boot.get() + "12".repeat(16) + "zdbsg1z";
        assertThat(discovery.resolveDirectPodUrlByQueryId("20261201_000000_00001_uqpab")).isEmpty(); // native Trino coordinator
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(query.replace("zdbsg1z", "zforeignz")))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(503));
        when(store.isLoaded()).thenReturn(true);
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(query.replace("zdbsg1z", "zforeignz")))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(410));

        readyStatus.set(503);
        discovery.refreshGroup(group);
        // Draining pods remain routable via bootId + /livez without Redis or local query caches.
        assertThat(discovery.resolveDirectPodUrlByQueryId(query)).contains("http://127.0.0.1:" + group.port());

        boot.set("ef".repeat(16)); // the same IP now belongs to a different process
        discovery.refreshGroup(group);
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(query))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(503));
        discovery.refreshGroup(group);
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(query))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(410));
        assertThat(discovery.selectHealthyInstance(group)).isEmpty();
    }

    @Test
    void unknownOwnerStaysRetryableDuringDnsPropagationGraceThenBecomesGone()
            throws Exception
    {
        group = new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null, "db", "adapters.test",
                readyPod.getAddress().getPort(), SelectionStrategy.ROUND_ROBIN);
        UqpServingSnapshotStore store = mock(UqpServingSnapshotStore.class);
        when(store.getSnapshot()).thenReturn(new ServingSnapshot("v1", List.of(), Map.of(), Set.of(), Map.of(group.name(), group),
                Map.of(), Map.of(), Map.of(), Map.of()));
        when(store.isLoaded()).thenReturn(true);
        discovery.stop();
        discovery = new HeadlessAdapterDiscovery(UqpConfig.fromProperties(Map.of("uqp.mode", "serving")), null, store, resolver,
                Duration.ofSeconds(30), Duration.ofMillis(250));
        discovery.refreshGroup(group);

        String missingQuery = "20261201_000000_00001_uqpa" + "cd".repeat(16) + "12".repeat(16) + "zdbsg1z";
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(missingQuery))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(503));
        // A refresh that started before DNS cache grace elapsed must not prematurely declare 410.
        discovery.refreshGroup(group);
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(missingQuery))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(503));

        // Another brand-new bootId that appears before grace expires resolves cleanly.
        String surgedBoot = "ef".repeat(16);
        String surgedQuery = "20261201_000000_00002_uqpa" + surgedBoot + "34".repeat(16) + "zdbsg1z";
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(surgedQuery))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(503));
        boot.set(surgedBoot);
        discovery.refreshGroup(group);
        assertThat(discovery.resolveDirectPodUrlByQueryId(surgedQuery)).contains("http://127.0.0.1:" + group.port());

        // Once the grace period has passed and a fresh scan still does not see missingQuery, 410 is returned.
        Thread.sleep(300);
        discovery.refreshGroup(group);
        assertThatThrownBy(() -> discovery.resolveDirectPodUrlByQueryId(missingQuery))
                .isInstanceOfSatisfying(OwnerRouteException.class, e -> assertThat(e.status()).isEqualTo(410));
    }

    @Test
    void podsThatAreNotReadyAreLeftOut()
    {
        readyPod.stop(0);
        podStopped = true;
        discovery.refreshGroup(group);
        assertThat(discovery.selectHealthyInstance(group)).isEmpty();
    }

    private Optional<AdapterInstance> awaitInstance()
            throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Optional<AdapterInstance> instance = discovery.selectHealthyInstance(group);
            if (instance.isPresent()) {
                return instance;
            }
            Thread.sleep(20);
        }
        return Optional.empty();
    }
}
