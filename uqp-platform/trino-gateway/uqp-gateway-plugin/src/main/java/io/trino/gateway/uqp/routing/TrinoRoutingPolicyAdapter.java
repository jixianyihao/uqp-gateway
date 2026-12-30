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

import com.google.common.base.Splitter;
import io.airlift.http.client.HttpClientConfig;
import io.airlift.http.client.jetty.JettyHttpClient;
import io.airlift.log.Logger;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;
import io.trino.gateway.ha.config.RequestAnalyzerConfig;
import io.trino.gateway.ha.config.RulesExternalConfiguration;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.router.TrinoRequestUser;
import io.trino.gateway.ha.router.schema.RoutingSelectorResponse;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.TrinoRoutingSelectorMode;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.ResourceGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.TrinoRoutingPolicyMeta;
import jakarta.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;

import java.io.BufferedReader;
import java.io.StringReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.trino.gateway.ha.handler.HttpUtils.TRINO_QUERY_PROPERTIES;
import static io.trino.gateway.ha.handler.HttpUtils.TRINO_REQUEST_USER;
import static io.trino.gateway.ha.router.RoutingGroupSelector.ROUTING_GROUP_HEADER;
import static java.util.Objects.requireNonNull;

/**
 * Reuses Trino Gateway's native {@link RoutingGroupSelector} (FILE MVEL rules or EXTERNAL HTTP routing service)
 * inside UQP's analytic Trino path while enforcing UQP's multi-tenant security guardrails:
 * <ul>
 *   <li>Credential headers ({@code Authorization}, {@code Cookie}, forwarded headers, client {@code X-Uqp-*}) are
 *       stripped before calling the selector, and UQP-verified identity/tenant/tag headers are injected.</li>
 *   <li>A returned routing group must belong to the current tenant's allowed Trino routing groups.</li>
 *   <li>{@code externalHeaders} may only tighten the 4 Trino per-query limit session properties or add non-{@code uqp.*}
 *       client tags; privileged headers are ignored and loosened/forbidden limits fall back to static routing.</li>
 *   <li>Any error or timeout falls back safely to the static resource-group routing without failing the query.</li>
 * </ul>
 */
public class TrinoRoutingPolicyAdapter
{
    private static final Logger log = Logger.get(TrinoRoutingPolicyAdapter.class);
    private static final int SHADOW_QUEUE_CAPACITY = 256;
    private static final Splitter COMMA_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final Splitter PAIR_SPLITTER = Splitter.on('=').trimResults();

    private static final Set<String> STRIPPED_HEADERS = Set.of(
            "authorization",
            "proxy-authorization",
            "cookie",
            "forwarded",
            "x-forwarded-for",
            "x-forwarded-proto",
            "x-forwarded-host",
            "x-forwarded-port",
            "x-trino-user",
            "x-trino-routing-group",
            "x-trino-client-tags");

    private static final Set<String> DURATION_LIMIT_KEYS = Set.of(
            "query_max_run_time",
            "query_max_cpu_time");

    private static final Set<String> DATA_SIZE_LIMIT_KEYS = Set.of(
            "query_max_scan_physical_bytes",
            "query_max_memory");

    public record Context(
            HttpServletRequest request,
            String account,
            String tenant,
            @Nullable String workload,
            String cid,
            String resourceGroup,
            String staticTrinoGroup,
            Set<String> allowedTrinoGroups,
            List<String> baseClientTags,
            Map<String, String> gatewayLimits,
            @Nullable TrinoRoutingPolicyMeta dynamicPolicy,
            @Nullable String vipTier)
    {
        public Context(
                HttpServletRequest request,
                String account,
                String tenant,
                @Nullable String workload,
                String cid,
                String resourceGroup,
                String staticTrinoGroup,
                Set<String> allowedTrinoGroups,
                List<String> baseClientTags,
                Map<String, String> gatewayLimits)
        {
            this(request, account, tenant, workload, cid, resourceGroup, staticTrinoGroup,
                    allowedTrinoGroups, baseClientTags, gatewayLimits, null, null);
        }

        public Context
        {
            requireNonNull(request, "request is null");
            requireNonNull(account, "account is null");
            requireNonNull(tenant, "tenant is null");
            requireNonNull(cid, "cid is null");
            requireNonNull(resourceGroup, "resourceGroup is null");
            requireNonNull(staticTrinoGroup, "staticTrinoGroup is null");
            allowedTrinoGroups = Set.copyOf(requireNonNull(allowedTrinoGroups, "allowedTrinoGroups is null"));
            baseClientTags = List.copyOf(requireNonNull(baseClientTags, "baseClientTags is null"));
            gatewayLimits = Map.copyOf(requireNonNull(gatewayLimits, "gatewayLimits is null"));
        }
    }

    public record Selection(
            String trinoGroup,
            Map<String, String> tighterLimits,
            List<String> extraClientTags,
            String outcome,
            boolean applied,
            @Nullable Map<String, Object> auditInfo)
    {
        public Selection
        {
            requireNonNull(trinoGroup, "trinoGroup is null");
            tighterLimits = Map.copyOf(requireNonNull(tighterLimits, "tighterLimits is null"));
            extraClientTags = List.copyOf(requireNonNull(extraClientTags, "extraClientTags is null"));
            requireNonNull(outcome, "outcome is null");
        }
    }

    private record DynamicExternalSelector(String cacheKey, JettyHttpClient client, RoutingGroupSelector selector) {}

    private final TrinoRoutingSelectorMode mode;
    private final int canaryPercent;
    @Nullable
    private final RoutingGroupSelector selector;
    private final IntSupplier canarySampler;
    private final Object shadowLock = new Object();
    @Nullable
    private volatile ExecutorService shadowExecutor;
    private final Object dynamicSelectorLock = new Object();
    @Nullable
    private volatile DynamicExternalSelector dynamicExternal;
    private final java.util.Set<JettyHttpClient> retiringClients = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ScheduledExecutorService clientCloser = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "uqp-routing-client-closer");
        t.setDaemon(true);
        return t;
    });

    private final AtomicLong invocations = new AtomicLong();
    private final AtomicLong applied = new AtomicLong();
    private final AtomicLong shadowed = new AtomicLong();
    private final AtomicLong shadowDropped = new AtomicLong();
    private final AtomicLong fallbacks = new AtomicLong();
    private final AtomicLong guardrailRejections = new AtomicLong();

    public TrinoRoutingPolicyAdapter(UqpConfig config, @Nullable RoutingGroupSelector selector)
    {
        this(config, selector, () -> ThreadLocalRandom.current().nextInt(100));
    }

    TrinoRoutingPolicyAdapter(UqpConfig config, @Nullable RoutingGroupSelector selector, IntSupplier canarySampler)
    {
        requireNonNull(config, "config is null");
        this.mode = config.trinoRoutingSelectorMode();
        this.canaryPercent = config.trinoRoutingSelectorCanaryPercent();
        this.selector = selector;
        this.canarySampler = requireNonNull(canarySampler, "canarySampler is null");
    }

    @PreDestroy
    public void shutdown()
    {
        ExecutorService exec;
        synchronized (shadowLock) {
            exec = shadowExecutor;
            shadowExecutor = null;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
        DynamicExternalSelector ext;
        synchronized (dynamicSelectorLock) {
            ext = dynamicExternal;
            dynamicExternal = null;
        }
        if (ext != null) {
            ext.client().close();
        }
        clientCloser.shutdownNow();
        for (JettyHttpClient retiring : List.copyOf(retiringClients)) {
            if (retiringClients.remove(retiring)) {
                try {
                    retiring.close();
                }
                catch (RuntimeException e) {
                    log.debug(e, "Error closing retiring routing HttpClient during shutdown");
                }
            }
        }
    }

    private ExecutorService shadowExecutor()
    {
        ExecutorService exec = shadowExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (shadowLock) {
            if (shadowExecutor == null) {
                shadowExecutor = new ThreadPoolExecutor(
                        1,
                        2,
                        60L,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(SHADOW_QUEUE_CAPACITY),
                        daemonThreadsNamed("uqp-routing-shadow-%s"));
            }
            return shadowExecutor;
        }
    }

    @Nullable
    private RoutingGroupSelector resolveSelector(@Nullable TrinoRoutingPolicyMeta effectivePolicy)
    {
        if (effectivePolicy != null && !effectivePolicy.externalUrl().isBlank()) {
            return dynamicExternalSelector(effectivePolicy.externalUrl(), effectivePolicy.timeoutMs());
        }
        return selector;
    }

    private RoutingGroupSelector dynamicExternalSelector(String externalUrl, int timeoutMs)
    {
        String key = externalUrl + "|" + timeoutMs;
        DynamicExternalSelector current = dynamicExternal;
        if (current != null && current.cacheKey().equals(key)) {
            return current.selector();
        }
        synchronized (dynamicSelectorLock) {
            current = dynamicExternal;
            if (current != null && current.cacheKey().equals(key)) {
                return current.selector();
            }
            Duration timeout = new Duration(timeoutMs, TimeUnit.MILLISECONDS);
            HttpClientConfig clientConfig = new HttpClientConfig()
                    .setConnectTimeout(timeout)
                    .setRequestTimeout(timeout);
            if (java.nio.file.Files.isRegularFile(io.trino.gateway.uqp.config.PemTrust.DEFAULT_CA_BUNDLE)) {
                clientConfig.setTrustStorePath(io.trino.gateway.uqp.config.PemTrust.DEFAULT_CA_BUNDLE.toString());
            }
            JettyHttpClient client = new JettyHttpClient(clientConfig);
            RoutingGroupSelector built;
            try {
                RulesExternalConfiguration externalConfig = new RulesExternalConfiguration();
                externalConfig.setUrlPath(externalUrl);
                externalConfig.setExcludeHeaders(List.of("Authorization", "Cookie", "Proxy-Authorization"));
                externalConfig.setPropagateErrors(false);
                RequestAnalyzerConfig analyzerConfig = new RequestAnalyzerConfig();
                analyzerConfig.setAnalyzeRequest(true);
                built = RoutingGroupSelector.byRoutingExternal(client, externalConfig, analyzerConfig);
            }
            catch (RuntimeException e) {
                try {
                    client.close();
                }
                catch (RuntimeException closeEx) {
                    e.addSuppressed(closeEx);
                }
                throw e;
            }
            DynamicExternalSelector next = new DynamicExternalSelector(key, client, built);
            dynamicExternal = next;
            if (current != null) {
                JettyHttpClient oldClient = current.client();
                retiringClients.add(oldClient);
                var _ = clientCloser.schedule(() -> {
                    if (retiringClients.remove(oldClient)) {
                        try {
                            oldClient.close();
                        }
                        catch (RuntimeException e) {
                            log.debug(e, "Error closing retired routing HttpClient");
                        }
                    }
                }, 15, TimeUnit.SECONDS);
            }
            return built;
        }
    }

    /**
     * Allowed Trino routing groups for {@code tenant}: when {@code uqp_tenant_allow} has loaded, enforces that exact
     * allow-list; otherwise falls back to groups referenced by the tenant's resource groups plus {@code staticTrinoGroup}.
     */
    public static Set<String> allowedTrinoGroups(AnalyticSnapshot snapshot, String tenant, String staticTrinoGroup)
    {
        if (snapshot != null && tenant != null && snapshot.tenantAllowLoaded()) {
            Set<String> explicit = snapshot.tenantAllowedTrinoGroups().get(tenant);
            return explicit == null ? Set.of() : Set.copyOf(explicit);
        }
        Set<String> allowed = new TreeSet<>();
        if (staticTrinoGroup != null && !staticTrinoGroup.isBlank()) {
            allowed.add(staticTrinoGroup.trim());
        }
        if (snapshot != null && tenant != null) {
            Set<String> explicit = snapshot.tenantAllowedTrinoGroups().get(tenant);
            if (explicit != null) {
                allowed.addAll(explicit);
            }
            for (ResourceGroupMeta rg : snapshot.resourceGroups().values()) {
                if (tenant.equals(rg.tenant()) && rg.trinoGroup() != null && !rg.trinoGroup().isBlank()) {
                    allowed.add(rg.trinoGroup().trim());
                }
            }
        }
        return Set.copyOf(allowed);
    }

    /**
     * Fast pre-check so callers skip copying allowed groups, tags, limits, and building a Context when dynamic routing is OFF.
     */
    public boolean isEnabled(@Nullable TrinoRoutingPolicyMeta dynamic)
    {
        boolean useDynamic = dynamic != null && (dynamic.operatorConfigured() || dynamic.mode() != TrinoRoutingSelectorMode.OFF || this.mode == TrinoRoutingSelectorMode.OFF);
        TrinoRoutingSelectorMode effectiveMode = useDynamic ? dynamic.mode() : this.mode;
        if (effectiveMode == TrinoRoutingSelectorMode.OFF) {
            return false;
        }
        boolean hasExternalUrl = useDynamic && dynamic != null && !dynamic.externalUrl().isBlank();
        return hasExternalUrl || this.selector != null;
    }

    public Selection select(Context ctx)
    {
        requireNonNull(ctx, "ctx is null");
        TrinoRoutingPolicyMeta dynamic = ctx.dynamicPolicy();
        boolean useDynamic = dynamic != null && (dynamic.operatorConfigured() || dynamic.mode() != TrinoRoutingSelectorMode.OFF || this.mode == TrinoRoutingSelectorMode.OFF);
        TrinoRoutingSelectorMode effectiveMode = useDynamic ? dynamic.mode() : this.mode;
        int effectiveCanary = useDynamic ? dynamic.canaryPercent() : this.canaryPercent;

        if (effectiveMode == TrinoRoutingSelectorMode.OFF) {
            return staticSelection(ctx, "OFF", null);
        }
        boolean hasExternalUrl = useDynamic && dynamic != null && !dynamic.externalUrl().isBlank();
        if (!hasExternalUrl && this.selector == null) {
            return staticSelection(ctx, "OFF", null);
        }
        if (effectiveMode == TrinoRoutingSelectorMode.CANARY) {
            if (effectiveCanary <= 0 || (effectiveCanary < 100 && canarySampler.getAsInt() >= effectiveCanary)) {
                return staticSelection(ctx, "CANARY_SKIP", null);
            }
        }

        RoutingGroupSelector activeSelector;
        try {
            activeSelector = resolveSelector(useDynamic ? dynamic : null);
        }
        catch (RuntimeException e) {
            fallbacks.incrementAndGet();
            log.warn(e, "Trino routing selector initialization failed for tenant=%s rg=%s; falling back to static group %s",
                    ctx.tenant(), ctx.resourceGroup(), ctx.staticTrinoGroup());
            return staticSelection(ctx, "FALLBACK_ERROR",
                    auditRecord(effectiveMode, "FALLBACK_ERROR", ctx.staticTrinoGroup(), null, 0, e.getClass().getSimpleName(), List.of()));
        }
        if (activeSelector == null) {
            return staticSelection(ctx, "OFF", null);
        }

        SanitizedSelectorRequest sanitized = SanitizedSelectorRequest.from(ctx);
        if (effectiveMode == TrinoRoutingSelectorMode.SHADOW) {
            return scheduleShadow(ctx, sanitized, activeSelector, effectiveMode);
        }
        return evaluateSync(ctx, sanitized, activeSelector, effectiveMode);
    }

    private Selection scheduleShadow(Context ctx, SanitizedSelectorRequest sanitized, RoutingGroupSelector activeSelector, TrinoRoutingSelectorMode effectiveMode)
    {
        try {
            shadowExecutor().execute(() -> runShadow(ctx, sanitized, activeSelector));
            return staticSelection(ctx, "SHADOW", auditRecord(effectiveMode, "SHADOW", ctx.staticTrinoGroup(), null, -1, null, List.of()));
        }
        catch (RejectedExecutionException e) {
            shadowDropped.incrementAndGet();
            log.debug("Trino routing shadow queue full; skipped shadow evaluation for tenant=%s rg=%s", ctx.tenant(), ctx.resourceGroup());
            return staticSelection(ctx, "SHADOW_DROPPED", auditRecord(effectiveMode, "SHADOW_DROPPED", ctx.staticTrinoGroup(), null, -1, "SHADOW_QUEUE_FULL", List.of()));
        }
    }

    private void runShadow(Context ctx, SanitizedSelectorRequest sanitized, RoutingGroupSelector activeSelector)
    {
        invocations.incrementAndGet();
        shadowed.incrementAndGet();
        long startNanos = System.nanoTime();
        try {
            RoutingSelectorResponse response = activeSelector.findRoutingDestination(sanitized);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            ValidationResult validated = validate(ctx, response);
            if (!validated.valid()) {
                guardrailRejections.incrementAndGet();
                log.debug("Trino routing shadow rejected by guardrail (%s) for tenant=%s static=%s proposed=%s in %dms",
                        validated.rejectReason(), ctx.tenant(), ctx.staticTrinoGroup(), validated.proposedGroup(), elapsedMs);
                return;
            }
            log.debug("Trino routing shadow tenant=%s static=%s proposed=%s tighterLimits=%s in %dms",
                    ctx.tenant(), ctx.staticTrinoGroup(), validated.trinoGroup(), validated.tighterLimits().keySet(), elapsedMs);
        }
        catch (RuntimeException e) {
            fallbacks.incrementAndGet();
            log.debug(e, "Trino routing shadow invocation failed for tenant=%s static=%s", ctx.tenant(), ctx.staticTrinoGroup());
        }
    }

    private Selection evaluateSync(Context ctx, SanitizedSelectorRequest sanitized, RoutingGroupSelector activeSelector, TrinoRoutingSelectorMode effectiveMode)
    {
        invocations.incrementAndGet();
        long startNanos = System.nanoTime();
        RoutingSelectorResponse response;
        try {
            response = activeSelector.findRoutingDestination(sanitized);
        }
        catch (RuntimeException e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            fallbacks.incrementAndGet();
            log.warn(e, "Trino routing selector failed after %dms for tenant=%s rg=%s; falling back to static group %s",
                    elapsedMs, ctx.tenant(), ctx.resourceGroup(), ctx.staticTrinoGroup());
            return staticSelection(ctx, "FALLBACK_ERROR",
                    auditRecord(effectiveMode, "FALLBACK_ERROR", ctx.staticTrinoGroup(), null, elapsedMs, e.getClass().getSimpleName(), List.of()));
        }

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (response == null) {
            return staticSelection(ctx, "PASS_THROUGH",
                    auditRecord(effectiveMode, "PASS_THROUGH", ctx.staticTrinoGroup(), null, elapsedMs, null, List.of()));
        }

        ValidationResult validated = validate(ctx, response);
        if (!validated.valid()) {
            guardrailRejections.incrementAndGet();
            log.warn("Trino routing selector decision rejected by guardrail (%s) for tenant=%s rg=%s (proposed=%s); falling back to %s",
                    validated.rejectReason(), ctx.tenant(), ctx.resourceGroup(), validated.proposedGroup(), ctx.staticTrinoGroup());
            return staticSelection(ctx, "GUARDRAIL_REJECTED",
                    auditRecord(effectiveMode, "GUARDRAIL_REJECTED", ctx.staticTrinoGroup(), validated.proposedGroup(), elapsedMs, validated.rejectReason(), validated.ignoredHeaders()));
        }

        boolean changed = !validated.trinoGroup().equals(ctx.staticTrinoGroup())
                || !validated.tighterLimits().isEmpty()
                || !validated.extraClientTags().isEmpty();
        String outcome = changed ? "APPLIED" : "UNCHANGED";
        if (changed) {
            applied.incrementAndGet();
        }
        return new Selection(
                validated.trinoGroup(),
                validated.tighterLimits(),
                validated.extraClientTags(),
                outcome,
                changed,
                auditRecord(effectiveMode, outcome, validated.trinoGroup(), validated.proposedGroup(), elapsedMs, null, validated.ignoredHeaders()));
    }

    private static ValidationResult validate(Context ctx, @Nullable RoutingSelectorResponse response)
    {
        if (response == null) {
            return ValidationResult.accepted(ctx.staticTrinoGroup(), null, Map.of(), List.of(), List.of());
        }
        String proposedGroup = trimToNull(response.routingGroup());
        if (proposedGroup != null && !ctx.allowedTrinoGroups().contains(proposedGroup)) {
            return ValidationResult.rejected(proposedGroup, "ROUTING_GROUP_NOT_ALLOWED", List.of());
        }
        String effectiveGroup = proposedGroup != null ? proposedGroup : ctx.staticTrinoGroup();

        Map<String, String> tighterLimits = new LinkedHashMap<>();
        List<String> extraClientTags = new ArrayList<>();
        List<String> ignoredHeaders = new ArrayList<>();

        Map<String, String> externalHeaders = response.externalHeaders();
        if (externalHeaders != null && !externalHeaders.isEmpty()) {
            for (Map.Entry<String, String> entry : externalHeaders.entrySet()) {
                String headerName = entry.getKey();
                String headerValue = entry.getValue();
                if (headerName == null || headerValue == null) {
                    continue;
                }
                String normalizedHeader = headerName.trim().toLowerCase(Locale.ROOT);
                if ("x-trino-session".equals(normalizedHeader)) {
                    String rejectReason = parseAndValidateSessionLimits(headerValue, ctx.gatewayLimits(), tighterLimits);
                    if (rejectReason != null) {
                        return ValidationResult.rejected(proposedGroup, rejectReason, ignoredHeaders);
                    }
                }
                else if ("x-trino-client-tags".equals(normalizedHeader)) {
                    String rejectReason = parseAndValidateClientTags(headerValue, extraClientTags);
                    if (rejectReason != null) {
                        return ValidationResult.rejected(proposedGroup, rejectReason, ignoredHeaders);
                    }
                }
                else {
                    // Never forward arbitrary external headers (e.g. X-Trino-User, Authorization, X-Uqp-*)
                    ignoredHeaders.add(headerName);
                }
            }
        }
        return ValidationResult.accepted(effectiveGroup, proposedGroup, tighterLimits, extraClientTags, ignoredHeaders);
    }

    @Nullable
    private static String parseAndValidateSessionLimits(
            String sessionHeader,
            Map<String, String> baseGatewayLimits,
            Map<String, String> tighterOut)
    {
        for (String item : COMMA_SPLITTER.split(sessionHeader)) {
            List<String> pair = PAIR_SPLITTER.splitToList(item);
            if (pair.size() != 2 || pair.getFirst().isEmpty() || pair.get(1).isEmpty()) {
                return "INVALID_SESSION_HEADER";
            }
            String key = decode(pair.getFirst()).toLowerCase(Locale.ROOT);
            String value = decode(pair.get(1));
            if (DURATION_LIMIT_KEYS.contains(key)) {
                Duration candidate;
                try {
                    candidate = Duration.valueOf(value);
                }
                catch (IllegalArgumentException e) {
                    return "INVALID_LIMIT_VALUE";
                }
                if (candidate.toMillis() <= 0) {
                    return "INVALID_LIMIT_VALUE";
                }
                String currentRaw = tighterOut.getOrDefault(key, baseGatewayLimits.get(key));
                if (currentRaw != null) {
                    Duration current = Duration.valueOf(currentRaw);
                    if (candidate.compareTo(Duration.valueOf(baseGatewayLimits.getOrDefault(key, currentRaw))) > 0) {
                        return "LIMIT_LOOSENED";
                    }
                    if (candidate.compareTo(current) < 0) {
                        tighterOut.put(key, value);
                    }
                }
                else {
                    tighterOut.put(key, value);
                }
            }
            else if (DATA_SIZE_LIMIT_KEYS.contains(key)) {
                DataSize candidate;
                try {
                    candidate = DataSize.valueOf(value);
                }
                catch (IllegalArgumentException e) {
                    return "INVALID_LIMIT_VALUE";
                }
                if (candidate.toBytes() <= 0) {
                    return "INVALID_LIMIT_VALUE";
                }
                String currentRaw = tighterOut.getOrDefault(key, baseGatewayLimits.get(key));
                if (currentRaw != null) {
                    DataSize current = DataSize.valueOf(currentRaw);
                    if (candidate.compareTo(DataSize.valueOf(baseGatewayLimits.getOrDefault(key, currentRaw))) > 0) {
                        return "LIMIT_LOOSENED";
                    }
                    if (candidate.compareTo(current) < 0) {
                        tighterOut.put(key, value);
                    }
                }
                else {
                    tighterOut.put(key, value);
                }
            }
            else {
                return "SESSION_PROPERTY_NOT_ALLOWED";
            }
        }
        return null;
    }

    @Nullable
    private static String parseAndValidateClientTags(String tagHeader, List<String> extraTagsOut)
    {
        for (String tag : COMMA_SPLITTER.split(tagHeader)) {
            if (tag.toLowerCase(Locale.ROOT).startsWith("uqp.")) {
                return "RESERVED_TAG_NOT_ALLOWED";
            }
            extraTagsOut.add(tag);
        }
        return null;
    }

    private static Map<String, Object> auditRecord(
            TrinoRoutingSelectorMode effectiveMode,
            String outcome,
            String selectedGroup,
            @Nullable String proposedGroup,
            long elapsedMs,
            @Nullable String reason,
            List<String> ignoredHeaders)
    {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("mode", effectiveMode.name());
        info.put("outcome", outcome);
        info.put("selectedGroup", selectedGroup);
        if (proposedGroup != null) {
            info.put("proposedGroup", proposedGroup);
        }
        if (elapsedMs >= 0) {
            info.put("latencyMs", elapsedMs);
        }
        if (reason != null) {
            info.put("reason", reason);
        }
        if (!ignoredHeaders.isEmpty()) {
            info.put("ignoredHeaders", List.copyOf(ignoredHeaders));
        }
        return Collections.unmodifiableMap(info);
    }

    private static Selection staticSelection(Context ctx, String outcome, @Nullable Map<String, Object> auditInfo)
    {
        return new Selection(ctx.staticTrinoGroup(), Map.of(), List.of(), outcome, false, auditInfo);
    }

    private static String decode(String text)
    {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8).trim();
        }
        catch (IllegalArgumentException e) {
            return text.trim();
        }
    }

    @Nullable
    private static String trimToNull(@Nullable String value)
    {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public long invocations()
    {
        return invocations.get();
    }

    public long applied()
    {
        return applied.get();
    }

    public long shadowed()
    {
        return shadowed.get();
    }

    public long shadowDropped()
    {
        return shadowDropped.get();
    }

    public long fallbacks()
    {
        return fallbacks.get();
    }

    public long guardrailRejections()
    {
        return guardrailRejections.get();
    }

    private record ValidationResult(
            boolean valid,
            @Nullable String trinoGroup,
            @Nullable String proposedGroup,
            Map<String, String> tighterLimits,
            List<String> extraClientTags,
            @Nullable String rejectReason,
            List<String> ignoredHeaders)
    {
        static ValidationResult accepted(
                String trinoGroup,
                @Nullable String proposedGroup,
                Map<String, String> tighterLimits,
                List<String> extraClientTags,
                List<String> ignoredHeaders)
        {
            return new ValidationResult(true, trinoGroup, proposedGroup, tighterLimits, extraClientTags, null, ignoredHeaders);
        }

        static ValidationResult rejected(@Nullable String proposedGroup, String rejectReason, List<String> ignoredHeaders)
        {
            return new ValidationResult(false, null, proposedGroup, Map.of(), List.of(), rejectReason, ignoredHeaders);
        }
    }

    /**
     * Immutable, credential-free snapshot of the request passed into Trino Gateway's {@link RoutingGroupSelector}.
     * Safe for both synchronous evaluation and asynchronous {@code SHADOW} threads after the servlet request finishes.
     */
    static final class SanitizedSelectorRequest
            extends HttpServletRequestWrapper
    {
        private final String method;
        private final String requestUri;
        @Nullable
        private final String requestUrl;
        @Nullable
        private final String queryString;
        @Nullable
        private final String scheme;
        @Nullable
        private final String serverName;
        private final int serverPort;
        @Nullable
        private final String protocol;
        @Nullable
        private final String contextPath;
        @Nullable
        private final String servletPath;
        @Nullable
        private final String pathInfo;
        @Nullable
        private final String contentType;
        @Nullable
        private final String characterEncoding;
        @Nullable
        private final String remoteAddr;
        @Nullable
        private final String remoteHost;
        private final int remotePort;
        @Nullable
        private final String localName;
        @Nullable
        private final String localAddr;
        private final int localPort;
        private final boolean secure;
        private final String remoteUser;
        private final Map<String, String[]> parameters;
        private final Map<String, List<String>> headers;
        private final Map<String, Object> attributes;

        private SanitizedSelectorRequest(
                HttpServletRequest original,
                String method,
                String requestUri,
                @Nullable String requestUrl,
                @Nullable String queryString,
                @Nullable String scheme,
                @Nullable String serverName,
                int serverPort,
                @Nullable String protocol,
                @Nullable String contextPath,
                @Nullable String servletPath,
                @Nullable String pathInfo,
                @Nullable String contentType,
                @Nullable String characterEncoding,
                @Nullable String remoteAddr,
                @Nullable String remoteHost,
                int remotePort,
                @Nullable String localName,
                @Nullable String localAddr,
                int localPort,
                boolean secure,
                String remoteUser,
                Map<String, String[]> parameters,
                Map<String, List<String>> headers,
                Map<String, Object> attributes)
        {
            super(original);
            this.method = method;
            this.requestUri = requestUri;
            this.requestUrl = requestUrl;
            this.queryString = queryString;
            this.scheme = scheme;
            this.serverName = serverName;
            this.serverPort = serverPort;
            this.protocol = protocol;
            this.contextPath = contextPath;
            this.servletPath = servletPath;
            this.pathInfo = pathInfo;
            this.contentType = contentType;
            this.characterEncoding = characterEncoding;
            this.remoteAddr = remoteAddr;
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.localName = localName;
            this.localAddr = localAddr;
            this.localPort = localPort;
            this.secure = secure;
            this.remoteUser = remoteUser;
            this.parameters = parameters;
            this.headers = headers;
            this.attributes = attributes;
        }

        static SanitizedSelectorRequest from(Context ctx)
        {
            HttpServletRequest req = ctx.request();
            Map<String, List<String>> sanitizedHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            Enumeration<String> rawNames = req.getHeaderNames();
            if (rawNames != null) {
                for (String name : Collections.list(rawNames)) {
                    if (name == null || isStrippedHeader(name)) {
                        continue;
                    }
                    Enumeration<String> rawValues = req.getHeaders(name);
                    if (rawValues == null) {
                        continue;
                    }
                    List<String> values = new ArrayList<>();
                    for (String v : Collections.list(rawValues)) {
                        if (v != null) {
                            values.add(v);
                        }
                    }
                    if (!values.isEmpty()) {
                        sanitizedHeaders.merge(name, List.copyOf(values), (a, b) -> {
                            List<String> merged = new ArrayList<>(a);
                            merged.addAll(b);
                            return List.copyOf(merged);
                        });
                    }
                }
            }

            // Inject UQP-verified identity, tenant, tags and fallback routing group
            putHeader(sanitizedHeaders, "X-Trino-User", ctx.account());
            putHeader(sanitizedHeaders, ROUTING_GROUP_HEADER, ctx.staticTrinoGroup());
            if (!ctx.baseClientTags().isEmpty()) {
                putHeader(sanitizedHeaders, "X-Trino-Client-Tags", String.join(",", ctx.baseClientTags()));
            }
            putHeader(sanitizedHeaders, "X-Uqp-Tenant", ctx.tenant());
            putHeader(sanitizedHeaders, "X-Uqp-Resource-Group", ctx.resourceGroup());
            putHeader(sanitizedHeaders, "X-Uqp-Data-Source", ctx.cid());
            putHeader(sanitizedHeaders, "X-Uqp-Allowed-Routing-Groups", String.join(",", new TreeSet<>(ctx.allowedTrinoGroups())));
            if (ctx.workload() != null && !ctx.workload().isBlank()) {
                putHeader(sanitizedHeaders, "X-Uqp-Workload", ctx.workload());
            }
            if (ctx.vipTier() != null && !ctx.vipTier().isBlank() && !"NONE".equalsIgnoreCase(ctx.vipTier())) {
                putHeader(sanitizedHeaders, "X-Uqp-Vip-Tier", ctx.vipTier().trim().toUpperCase(Locale.ROOT));
            }

            Map<String, Object> safeAttributes = new LinkedHashMap<>();
            Enumeration<String> attrNames = req.getAttributeNames();
            if (attrNames != null) {
                for (String name : Collections.list(attrNames)) {
                    if (name == null || name.startsWith("uqp.") || TRINO_REQUEST_USER.equals(name)) {
                        continue;
                    }
                    Object value = req.getAttribute(name);
                    if (value != null) {
                        safeAttributes.put(name, value);
                    }
                }
            }
            // Also copy upstream TRINO_QUERY_PROPERTIES if present on a mock that omits getAttributeNames()
            Object queryProps = req.getAttribute(TRINO_QUERY_PROPERTIES);
            if (queryProps != null) {
                safeAttributes.put(TRINO_QUERY_PROPERTIES, queryProps);
            }
            safeAttributes.put(TRINO_REQUEST_USER, new TrinoRequestUser(Optional.of(ctx.account()), null));

            Map<String, String[]> safeParams = new LinkedHashMap<>();
            Map<String, String[]> rawParams = req.getParameterMap();
            if (rawParams != null) {
                rawParams.forEach((k, v) -> {
                    if (k != null && v != null) {
                        safeParams.put(k, v.clone());
                    }
                });
            }

            StringBuffer urlBuf = req.getRequestURL();
            return new SanitizedSelectorRequest(
                    req,
                    req.getMethod(),
                    req.getRequestURI(),
                    urlBuf == null ? null : urlBuf.toString(),
                    req.getQueryString(),
                    req.getScheme(),
                    req.getServerName(),
                    req.getServerPort(),
                    req.getProtocol(),
                    req.getContextPath(),
                    req.getServletPath(),
                    req.getPathInfo(),
                    req.getContentType(),
                    req.getCharacterEncoding(),
                    req.getRemoteAddr(),
                    req.getRemoteHost(),
                    req.getRemotePort(),
                    req.getLocalName(),
                    req.getLocalAddr(),
                    req.getLocalPort(),
                    req.isSecure(),
                    ctx.account(),
                    Collections.unmodifiableMap(safeParams),
                    sanitizedHeaders,
                    Collections.unmodifiableMap(safeAttributes));
        }

        private static boolean isStrippedHeader(String name)
        {
            String lower = name.toLowerCase(Locale.ROOT);
            return STRIPPED_HEADERS.contains(lower) || lower.startsWith("x-uqp-");
        }

        private static void putHeader(Map<String, List<String>> headers, String name, String value)
        {
            headers.put(name, List.of(value));
        }

        @Override
        public String getMethod()
        {
            return method;
        }

        @Override
        public String getRequestURI()
        {
            return requestUri;
        }

        @Override
        public StringBuffer getRequestURL()
        {
            return requestUrl == null ? null : new StringBuffer(requestUrl);
        }

        @Override
        public String getQueryString()
        {
            return queryString;
        }

        @Override
        public String getScheme()
        {
            return scheme;
        }

        @Override
        public String getServerName()
        {
            return serverName;
        }

        @Override
        public int getServerPort()
        {
            return serverPort;
        }

        @Override
        public String getProtocol()
        {
            return protocol;
        }

        @Override
        public String getContextPath()
        {
            return contextPath;
        }

        @Override
        public String getServletPath()
        {
            return servletPath;
        }

        @Override
        public String getPathInfo()
        {
            return pathInfo;
        }

        @Override
        public String getContentType()
        {
            return contentType;
        }

        @Override
        public String getCharacterEncoding()
        {
            return characterEncoding;
        }

        @Override
        public int getContentLength()
        {
            return 0;
        }

        @Override
        public long getContentLengthLong()
        {
            return 0L;
        }

        @Override
        public String getRemoteAddr()
        {
            return remoteAddr;
        }

        @Override
        public String getRemoteHost()
        {
            return remoteHost;
        }

        @Override
        public int getRemotePort()
        {
            return remotePort;
        }

        @Override
        public String getLocalName()
        {
            return localName;
        }

        @Override
        public String getLocalAddr()
        {
            return localAddr;
        }

        @Override
        public int getLocalPort()
        {
            return localPort;
        }

        @Override
        public boolean isSecure()
        {
            return secure;
        }

        @Override
        public String getRemoteUser()
        {
            return remoteUser;
        }

        @Override
        public String getAuthType()
        {
            return null;
        }

        @Override
        public Principal getUserPrincipal()
        {
            return null;
        }

        @Override
        public Cookie[] getCookies()
        {
            return null;
        }

        @Override
        public HttpSession getSession(boolean create)
        {
            return null;
        }

        @Override
        public HttpSession getSession()
        {
            return null;
        }

        @Override
        public Map<String, String[]> getParameterMap()
        {
            return parameters;
        }

        @Override
        public String getParameter(String name)
        {
            String[] values = parameters.get(name);
            return values == null || values.length == 0 ? null : values[0];
        }

        @Override
        public String[] getParameterValues(String name)
        {
            String[] values = parameters.get(name);
            return values == null ? null : values.clone();
        }

        @Override
        public Enumeration<String> getParameterNames()
        {
            return Collections.enumeration(new LinkedHashSet<>(parameters.keySet()));
        }

        @Override
        public String getHeader(String name)
        {
            if (name == null) {
                return null;
            }
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? null : values.getFirst();
        }

        @Override
        public int getIntHeader(String name)
        {
            String value = getHeader(name);
            return value == null ? -1 : Integer.parseInt(value.trim());
        }

        @Override
        public long getDateHeader(String name)
        {
            String value = getHeader(name);
            if (value == null) {
                return -1L;
            }
            try {
                return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            }
            catch (DateTimeParseException e) {
                throw new IllegalArgumentException("Cannot parse date header " + name + ": " + value, e);
            }
        }

        @Override
        public Enumeration<String> getHeaders(String name)
        {
            if (name == null) {
                return Collections.emptyEnumeration();
            }
            return Collections.enumeration(headers.getOrDefault(name, List.of()));
        }

        @Override
        public Enumeration<String> getHeaderNames()
        {
            return Collections.enumeration(new LinkedHashSet<>(headers.keySet()));
        }

        @Override
        public Object getAttribute(String name)
        {
            return name == null ? null : attributes.get(name);
        }

        @Override
        public Enumeration<String> getAttributeNames()
        {
            return Collections.enumeration(new LinkedHashSet<>(attributes.keySet()));
        }

        @Override
        public ServletInputStream getInputStream()
        {
            return EMPTY_INPUT_STREAM;
        }

        @Override
        public BufferedReader getReader()
        {
            return new BufferedReader(new StringReader(""));
        }

        private static final ServletInputStream EMPTY_INPUT_STREAM = new ServletInputStream()
        {
            @Override
            public boolean isFinished()
            {
                return true;
            }

            @Override
            public boolean isReady()
            {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {}

            @Override
            public int read()
            {
                return -1;
            }
        };
    }
}
