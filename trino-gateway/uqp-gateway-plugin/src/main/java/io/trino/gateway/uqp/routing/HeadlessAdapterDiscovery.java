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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.Objects.requireNonNull;

/**
 * Headless DNS supplies addresses, /livez identifies the running processes, and /readyz admits new work.
 * A draining process remains routable for its existing pages. DNS and probes run off the request thread.
 */
public class HeadlessAdapterDiscovery
{
    private static final Logger log = Logger.get(HeadlessAdapterDiscovery.class);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);
    private static final int REFRESH_THREADS = 4;
    // A group whose DNS keeps failing loses its instances after this long instead of keeping dead addresses forever
    private static final Duration STALE_AFTER = Duration.ofSeconds(30);
    // An unobserved bootId stays retryable (503) across JVM DNS TTL (3 s) and CoreDNS propagation before 410.
    private static final Duration NEW_OWNER_DNS_GRACE = Duration.ofSeconds(8);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern OWNER_ID = Pattern.compile("[0-9]{8}_[0-9]{6}_[0-9]{5}_uqpa([0-9a-f]{32})[0-9a-f]{32}z([a-z0-9]{1,32})z");
    private static final Pattern BOOT_ID = Pattern.compile("[0-9a-f]{32}");

    public record AdapterInstance(String groupName, String podHost, int port, String baseUrl) {}

    /** Resolves a headless service name to the addresses of its pods. */
    @FunctionalInterface
    interface Resolver
    {
        InetAddress[] resolve(String host)
                throws UnknownHostException;
    }

    private record GroupState(AdapterGroupMeta group, List<AdapterInstance> healthy, Map<String, AdapterInstance> owners,
            @Nullable Set<String> unidentifiedHosts, long startedNanos, long refreshedNanos) {}

    private record PodProbe(AdapterInstance instance, boolean ready, boolean identified, @Nullable String bootId) {}

    private record OwnerKey(AdapterGroupMeta group, String boot) {}

    public static final class OwnerRouteException
            extends RuntimeException
    {
        private final boolean gone;

        public OwnerRouteException(boolean gone)
        {
            super(gone ? "原 Adapter 进程已失效，无法继续这个查询" : "正在确认原 Adapter 实例，请稍后重试", null, false, false);
            this.gone = gone;
        }

        public int status() { return gone ? 410 : 503; }

        public String code() { return gone ? "ADAPTER_OWNER_GONE" : "ADAPTER_OWNER_UNAVAILABLE"; }
    }

    private final UqpConfig config;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final UqpServingSnapshotStore servingStore;
    private final Resolver resolver;
    // Wait for discovery started AFTER the miss: another gateway may just have submitted to a newly added pod.
    private final Cache<OwnerKey, Long> firstOwnerMiss = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();
    // A successful DNS scan can prove one known owner is gone even if an unrelated address did not answer /livez.
    private final Cache<OwnerKey, String> lastObservedHost = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(2))
            .build();
    private final long staleAfterNanos;
    private final long newOwnerDnsGraceNanos;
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
        this(config, analyticStore, servingStore, InetAddress::getAllByName,
                Duration.ofMillis(Math.max(STALE_AFTER.toMillis(), config.adapterDnsReloadInterval().toMillis() * 2)), NEW_OWNER_DNS_GRACE);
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
        this(config, analyticStore, servingStore, resolver, staleAfter, Duration.ZERO);
    }

    HeadlessAdapterDiscovery(
            UqpConfig config,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable UqpServingSnapshotStore servingStore,
            Resolver resolver,
            Duration staleAfter,
            Duration newOwnerDnsGrace)
    {
        this.config = requireNonNull(config, "config is null");
        this.analyticStore = analyticStore;
        this.servingStore = servingStore;
        this.resolver = requireNonNull(resolver, "resolver is null");
        this.staleAfterNanos = staleAfter.toNanos();
        this.newOwnerDnsGraceNanos = newOwnerDnsGrace.toNanos();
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
        List<AdapterInstance> instances = state == null || !group.equals(state.group()) ? List.of() : state.healthy();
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
        Matcher ownerId = OWNER_ID.matcher(queryId);
        if (ownerId.matches()) {
            String boot = ownerId.group(1);
            AdapterGroupMeta group = findGroupBySlug(ownerId.group(2));
            if (group == null) {
                boolean topologyLoaded = config.mode() == Mode.SERVING
                        ? servingStore != null && servingStore.isLoaded()
                        : analyticStore != null && analyticStore.isLoaded();
                throw new OwnerRouteException(topologyLoaded);
            }
            GroupState state = healthyByGroup.get(group.name());
            if (state != null && group.equals(state.group())) {
                AdapterInstance owner = state.owners().get(boot);
                if (owner != null && System.nanoTime() - state.refreshedNanos() <= staleAfterNanos) {
                    return Optional.of(owner.baseUrl());
                }
            }
            OwnerKey key = new OwnerKey(group, boot);
            long firstMiss = firstOwnerMiss.get(key, _ -> System.nanoTime());
            if (state != null && group.equals(state.group()) && state.unidentifiedHosts() != null
                    && System.nanoTime() - state.refreshedNanos() <= staleAfterNanos) {
                String previousHost = lastObservedHost.getIfPresent(key);
                boolean observedBefore = previousHost != null;
                boolean pastGrace = observedBefore
                        ? state.startedNanos() - firstMiss >= 0
                        : state.startedNanos() - firstMiss >= newOwnerDnsGraceNanos;
                if (pastGrace && (state.unidentifiedHosts().isEmpty()
                        || (observedBefore && !state.unidentifiedHosts().contains(previousHost)))) {
                    throw new OwnerRouteException(true);
                }
            }
            // A cold gateway starts immediately. Warm gateways already probe periodically.
            if (state == null || !group.equals(state.group())) {
                refreshAsync(group);
            }
            throw new OwnerRouteException(false);
        }
        // Format: yyyyMMdd_HHmmss_nnnnn_<groupSlug>x<ordinal>
        int lastUnderscore = queryId.lastIndexOf('_');
        if (lastUnderscore < 0 || lastUnderscore + 1 >= queryId.length()) {
            return Optional.empty();
        }
        String suffix = queryId.substring(lastUnderscore + 1);
        int xIdx = suffix.lastIndexOf('x');
        if (xIdx > 0 && xIdx + 1 < suffix.length()) {
            String ordinalStr = suffix.substring(xIdx + 1);
            AdapterGroupMeta group = findGroupBySlug(suffix.substring(0, xIdx));
            if (group != null && group.statefulSet() != null && !group.statefulSet().isBlank() && ordinalStr.chars().allMatch(Character::isDigit)) {
                String host = group.statefulSet() + "-" + ordinalStr + "." + group.headlessService();
                return Optional.of("http://" + host + ":" + group.port());
            }
        }
        // Real Trino coordinator IDs are five characters; preserve those even if they start with "uqpa".
        if (suffix.length() > 5 && suffix.startsWith("uqpa")) {
            throw new OwnerRouteException(true);
        }
        return Optional.empty();
    }

    private AdapterGroupMeta findGroupBySlug(String slug)
    {
        if (config.mode() == Mode.SERVING && servingStore != null) {
            for (AdapterGroupMeta ag : servingStore.getSnapshot().adapterGroups().values()) {
                if (slug.equals(ag.groupSlug()) && ag.servesEntry("serving")) {
                    return ag;
                }
            }
            return null;
        }
        if (analyticStore != null) {
            AdapterGroupMeta group = analyticStore.getSnapshot().adapterGroupsBySlug().get(slug);
            return group != null && group.servesEntry("analytic") ? group : null;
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
            String entry = config.mode() == Mode.SERVING ? "serving" : "analytic";
            List<AdapterGroupMeta> groups = groups().values().stream().filter(group -> group.servesEntry(entry)).toList();
            Set<String> names = groups.stream().map(AdapterGroupMeta::name).collect(toImmutableSet());
            healthyByGroup.keySet().retainAll(names);
            groups.forEach(this::refreshAsync);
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
        long startedNanos = System.nanoTime();
        InetAddress[] addrs;
        try {
            addrs = resolver.resolve(group.headlessService());
        }
        catch (UnknownHostException | RuntimeException e) {
            GroupState previous = healthyByGroup.get(group.name());
            if (previous != null) {
                boolean retain = group.equals(previous.group()) && startedNanos - previous.refreshedNanos() <= staleAfterNanos;
                healthyByGroup.put(group.name(), new GroupState(group, retain ? previous.healthy() : List.of(),
                        retain ? previous.owners() : Map.of(), null, startedNanos, previous.refreshedNanos()));
            }
            log.debug("Headless DNS lookup failed for %s (%s): %s", group.name(), group.headlessService(), e.getMessage());
            return;
        }
        // All pods are probed at once, so one hung pod costs one timeout, not one per pod
        List<CompletableFuture<PodProbe>> probes = new ArrayList<>();
        for (InetAddress addr : addrs) {
            String hostIp = addr.getHostAddress();
            String hostInUrl = hostIp.contains(":") ? "[" + hostIp + "]" : hostIp;
            String baseUrl = "http://" + hostInUrl + ":" + group.port();
            AdapterInstance instance = new AdapterInstance(group.name(), hostIp, group.port(), baseUrl);
            probes.add(probeLive(group, instance).thenCombine(probeReady(baseUrl),
                    (live, ready) -> new PodProbe(instance, live.identified() && ready, live.identified(), live.bootId())));
        }
        List<AdapterInstance> healthy = new ArrayList<>();
        Map<String, AdapterInstance> owners = new HashMap<>();
        Set<String> unidentifiedHosts = new HashSet<>();
        for (CompletableFuture<PodProbe> result : probes) {
            PodProbe probe = result.join();
            if (probe.ready()) {
                healthy.add(probe.instance());
            }
            if (probe.bootId() != null) {
                owners.put(probe.bootId(), probe.instance());
                lastObservedHost.put(new OwnerKey(group, probe.bootId()), probe.instance().podHost());
            }
            if (!probe.identified()) {
                unidentifiedHosts.add(probe.instance().podHost());
            }
        }
        healthyByGroup.put(group.name(), new GroupState(group, List.copyOf(healthy), Map.copyOf(owners), Set.copyOf(unidentifiedHosts), startedNanos, System.nanoTime()));
    }

    private CompletableFuture<PodProbe> probeLive(AdapterGroupMeta group, AdapterInstance instance)
    {
        PodProbe unknown = new PodProbe(instance, false, false, null);
        HttpRequest request = HttpRequest.newBuilder(URI.create(instance.baseUrl() + "/livez")).timeout(PROBE_TIMEOUT).GET().build();
        return probeClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.statusCode() != 200) {
                return unknown;
            }
            try {
                JsonNode info = MAPPER.readTree(response.body());
                if (info == null || !group.groupSlug().equals(info.path("slug").asText())) {
                    return unknown;
                }
                if (!info.has("bootId") && info.path("ordinal").isIntegralNumber()) {
                    return new PodProbe(instance, false, true, null); // legacy StatefulSet
                }
                String boot = info.path("bootId").asText();
                if (!BOOT_ID.matcher(boot).matches() || !group.name().equals(info.path("group").asText())
                        || !group.entry().equalsIgnoreCase(info.path("usage").asText()) || !group.kind().equalsIgnoreCase(info.path("kind").asText())) {
                    return unknown;
                }
                return new PodProbe(instance, false, true, boot);
            }
            catch (IOException e) {
                return unknown;
            }
        }).exceptionally(_ -> unknown);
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
