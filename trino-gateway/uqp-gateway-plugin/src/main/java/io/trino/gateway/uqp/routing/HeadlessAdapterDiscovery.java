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

import io.airlift.log.Logger;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import jakarta.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.Objects.requireNonNull;

/**
 * Discovers Adapter StatefulSet pods via Kubernetes Headless Service DNS every 5s
 * and probes /readyz (publishNotReadyAddresses=true keeps draining pods reachable for pagination).
 * Lookups and probes never run on a request thread: a group without healthy instances answers at once,
 * and its refresh runs in the background, at most one per group at a time.
 */
public class HeadlessAdapterDiscovery
{
    private static final Logger log = Logger.get(HeadlessAdapterDiscovery.class);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);
    private static final int REFRESH_THREADS = 4;
    // A group whose DNS keeps failing loses its instances after this long instead of keeping dead addresses forever
    private static final Duration STALE_AFTER = Duration.ofSeconds(30);

    public record AdapterInstance(String groupName, String podHost, int port, String baseUrl) {}

    /** Resolves a headless service name to the addresses of its pods. */
    @FunctionalInterface
    interface Resolver
    {
        InetAddress[] resolve(String host)
                throws UnknownHostException;
    }

    private record GroupState(List<AdapterInstance> healthy, long refreshedNanos) {}

    private final UqpConfig config;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final UqpServingSnapshotStore servingStore;
    private final Resolver resolver;
    private final long staleAfterNanos;
    private final HttpClient probeClient;
    private final ConcurrentHashMap<String, GroupState> healthyByGroup = new ConcurrentHashMap<>();
    private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
    private final Set<String> warnedStrategies = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, AtomicInteger> rrCounters = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-headless-adapter-discovery");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService refresher = Executors.newFixedThreadPool(REFRESH_THREADS, r -> {
        Thread t = new Thread(r, "uqp-headless-adapter-refresh");
        t.setDaemon(true);
        return t;
    });

    public HeadlessAdapterDiscovery(
            UqpConfig config,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable UqpServingSnapshotStore servingStore)
    {
        this(config, analyticStore, servingStore, InetAddress::getAllByName, STALE_AFTER);
        java.security.Security.setProperty("networkaddress.cache.ttl", "3");
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "1");
    }

    HeadlessAdapterDiscovery(
            UqpConfig config,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable UqpServingSnapshotStore servingStore,
            Resolver resolver,
            Duration staleAfter)
    {
        this.config = requireNonNull(config, "config is null");
        this.analyticStore = analyticStore;
        this.servingStore = servingStore;
        this.resolver = requireNonNull(resolver, "resolver is null");
        this.staleAfterNanos = staleAfter.toNanos();
        this.probeClient = HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build();
    }

    @PostConstruct
    public void start()
    {
        long delaySec = Math.max(2L, config.adapterDnsReloadInterval().toSeconds());
        var _ = scheduler.scheduleWithFixedDelay(this::refreshAllQuietly, 0, delaySec, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop()
    {
        scheduler.shutdownNow();
        refresher.shutdownNow();
    }

    public Optional<AdapterInstance> selectHealthyInstance(AdapterGroupMeta group)
    {
        GroupState state = healthyByGroup.get(group.name());
        List<AdapterInstance> instances = state == null ? List.of() : state.healthy();
        if (instances.isEmpty()) {
            // LLD 2.5: no healthy instance answers 503 at once; the group is looked up again in the background
            refreshAsync(group);
            return Optional.empty();
        }
        SelectionStrategy strategy = group.strategy() != null ? group.strategy() : SelectionStrategy.ROUND_ROBIN;
        if (strategy == SelectionStrategy.RANDOM) {
            return Optional.of(instances.get(ThreadLocalRandom.current().nextInt(instances.size())));
        }
        if (strategy != SelectionStrategy.ROUND_ROBIN && warnedStrategies.add(group.name())) {
            // The analytic config store refuses these; a serving snapshot may still carry one
            log.warn("Adapter group %s asks for %s, which adapter groups do not support; using ROUND_ROBIN", group.name(), strategy);
        }
        AtomicInteger idx = rrCounters.computeIfAbsent(group.name(), _ -> new AtomicInteger());
        int pos = Math.floorMod(idx.getAndIncrement(), instances.size());
        return Optional.of(instances.get(pos));
    }

    public Optional<String> resolveDirectPodUrlByQueryId(String queryId)
    {
        // Format: yyyyMMdd_HHmmss_nnnnn_<groupSlug>x<ordinal>
        int lastUnderscore = queryId.lastIndexOf('_');
        if (lastUnderscore < 0 || lastUnderscore + 1 >= queryId.length()) {
            return Optional.empty();
        }
        String suffix = queryId.substring(lastUnderscore + 1);
        int xIdx = suffix.lastIndexOf('x');
        if (xIdx <= 0 || xIdx + 1 >= suffix.length()) {
            return Optional.empty();
        }
        String groupSlug = suffix.substring(0, xIdx);
        String ordinalStr = suffix.substring(xIdx + 1);
        if (!ordinalStr.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        AdapterGroupMeta group = findGroupBySlug(groupSlug);
        if (group == null) {
            return Optional.empty();
        }
        String host = group.statefulSet() + "-" + ordinalStr + "." + group.headlessService();
        return Optional.of("http://" + host + ":" + group.port());
    }

    private AdapterGroupMeta findGroupBySlug(String slug)
    {
        if (config.mode() == Mode.SERVING && servingStore != null) {
            for (AdapterGroupMeta ag : servingStore.getSnapshot().adapterGroups().values()) {
                if (slug.equals(ag.groupSlug())) {
                    return ag;
                }
            }
            return null;
        }
        if (analyticStore != null) {
            return analyticStore.getSnapshot().adapterGroupsBySlug().get(slug);
        }
        return null;
    }

    private Map<String, AdapterGroupMeta> groups()
    {
        if (config.mode() == Mode.SERVING) {
            return servingStore != null ? servingStore.getSnapshot().adapterGroups() : Map.of();
        }
        return analyticStore != null ? analyticStore.getSnapshot().adapterGroupsByName() : Map.of();
    }

    void refreshAllQuietly()
    {
        try {
            Map<String, AdapterGroupMeta> groups = groups();
            Set<String> names = groups.values().stream().map(AdapterGroupMeta::name).collect(toImmutableSet());
            healthyByGroup.keySet().retainAll(names);
            groups.values().forEach(this::refreshAsync);
        }
        catch (RuntimeException e) {
            log.warn(e, "Error during headless adapter discovery refresh");
        }
    }

    // Single flight: a group already being refreshed is not queued again
    private void refreshAsync(AdapterGroupMeta group)
    {
        if (!refreshing.add(group.name())) {
            return;
        }
        try {
            refresher.execute(() -> {
                try {
                    refreshGroup(group);
                }
                catch (RuntimeException e) {
                    log.debug(e, "Refreshing adapter group %s failed", group.name());
                }
                finally {
                    refreshing.remove(group.name());
                }
            });
        }
        catch (RejectedExecutionException e) {
            refreshing.remove(group.name());
        }
    }

    void refreshGroup(AdapterGroupMeta group)
    {
        InetAddress[] addrs;
        try {
            addrs = resolver.resolve(group.headlessService());
        }
        catch (UnknownHostException | RuntimeException e) {
            GroupState previous = healthyByGroup.get(group.name());
            if (previous != null && !previous.healthy().isEmpty() && System.nanoTime() - previous.refreshedNanos() > staleAfterNanos) {
                healthyByGroup.put(group.name(), new GroupState(List.of(), previous.refreshedNanos()));
                log.warn("Headless DNS for adapter group %s (%s) keeps failing; its instances are dropped", group.name(), group.headlessService());
            }
            log.debug("Headless DNS lookup failed for %s (%s): %s", group.name(), group.headlessService(), e.getMessage());
            return;
        }
        // All pods are probed at once, so one hung pod costs one timeout, not one per pod
        List<CompletableFuture<Optional<AdapterInstance>>> probes = new ArrayList<>();
        for (InetAddress addr : addrs) {
            String hostIp = addr.getHostAddress();
            String hostInUrl = hostIp.contains(":") ? "[" + hostIp + "]" : hostIp;
            String baseUrl = "http://" + hostInUrl + ":" + group.port();
            probes.add(probeReady(baseUrl).thenApply(ready -> ready
                    ? Optional.of(new AdapterInstance(group.name(), hostIp, group.port(), baseUrl))
                    : Optional.empty()));
        }
        List<AdapterInstance> healthy = new ArrayList<>();
        for (CompletableFuture<Optional<AdapterInstance>> probe : probes) {
            probe.join().ifPresent(healthy::add);
        }
        healthyByGroup.put(group.name(), new GroupState(List.copyOf(healthy), System.nanoTime()));
    }

    private CompletableFuture<Boolean> probeReady(String baseUrl)
    {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/readyz"))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            return probeClient.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .thenApply(resp -> resp.statusCode() == 200)
                    .exceptionally(_ -> false);
        }
        catch (RuntimeException e) {
            return CompletableFuture.completedFuture(false);
        }
    }
}
