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
package io.trino.gateway.ha.handler;

import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.trino.gateway.ha.config.GatewayCookieConfigurationPropertiesProvider;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import io.trino.gateway.ha.config.ProxyBackendConfiguration;
import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.ha.handler.schema.RoutingTargetResponse;
import io.trino.gateway.ha.router.GatewayCookie;
import io.trino.gateway.ha.router.NoHealthyBackendException;
import io.trino.gateway.ha.router.OAuth2RoutingStore;
import io.trino.gateway.ha.router.OAuth2RoutingUtils;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.router.RoutingManager;
import io.trino.gateway.ha.router.schema.RoutingSelectorResponse;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor.InterceptResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static com.google.common.base.Strings.isNullOrEmpty;
import static io.trino.gateway.ha.handler.HttpUtils.USER_HEADER;
import static io.trino.gateway.ha.handler.ProxyUtils.buildUriWithNewCluster;
import static io.trino.gateway.ha.handler.ProxyUtils.extractQueryIdIfPresent;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN_TYPE;
import static java.util.Objects.requireNonNull;

public class RoutingTargetHandler
{
    private static final Logger log = Logger.get(RoutingTargetHandler.class);
    private final RoutingManager routingManager;
    private final OAuth2RoutingStore oauth2RoutingStore;
    private final RoutingGroupSelector routingGroupSelector;
    private final String defaultRoutingGroup;
    private final boolean unmatchedRequestFallbackEnabled;
    private final List<String> statementPaths;
    private final boolean requestAnalyserClientsUseV2Format;
    private final int requestAnalyserMaxBodySize;
    private final boolean cookiesEnabled;
    private final boolean oauth2RoutingEnabled;
    private final ProxyRequestInterceptor interceptor;

    public RoutingTargetHandler(
            RoutingManager routingManager,
            OAuth2RoutingStore oauth2RoutingStore,
            RoutingGroupSelector routingGroupSelector,
            HaGatewayConfiguration haGatewayConfiguration)
    {
        this(routingManager, oauth2RoutingStore, routingGroupSelector, haGatewayConfiguration, ProxyRequestInterceptor.NOOP);
    }

    @Inject
    public RoutingTargetHandler(
            RoutingManager routingManager,
            OAuth2RoutingStore oauth2RoutingStore,
            RoutingGroupSelector routingGroupSelector,
            HaGatewayConfiguration haGatewayConfiguration,
            ProxyRequestInterceptor interceptor)
    {
        this.routingManager = requireNonNull(routingManager);
        this.oauth2RoutingStore = requireNonNull(oauth2RoutingStore);
        this.routingGroupSelector = requireNonNull(routingGroupSelector);
        this.defaultRoutingGroup = haGatewayConfiguration.getRouting().getDefaultRoutingGroup();
        this.unmatchedRequestFallbackEnabled = haGatewayConfiguration.getRouting().isUnmatchedRequestFallbackEnabled();
        statementPaths = requireNonNull(haGatewayConfiguration.getStatementPaths());
        requestAnalyserClientsUseV2Format = haGatewayConfiguration.getRequestAnalyzerConfig().isClientsUseV2Format();
        requestAnalyserMaxBodySize = haGatewayConfiguration.getRequestAnalyzerConfig().getMaxBodySize();
        cookiesEnabled = GatewayCookieConfigurationPropertiesProvider.getInstance().isEnabled();
        oauth2RoutingEnabled = haGatewayConfiguration.getRouting().isOauth2RoutingEnabled();
        this.interceptor = requireNonNull(interceptor, "interceptor is null");
    }

    public RoutingTargetResponse resolveRouting(HttpServletRequest request)
    {
        InterceptResult intercept = interceptor.beforeRoute(request);
        HttpServletRequest effectiveRequest = (!intercept.headerOverrides().isEmpty() || !intercept.headersToRemove().isEmpty())
                ? new HeaderOverrideRequestWrapper(request, intercept.headerOverrides(), intercept.headersToRemove())
                : request;
        try {
            return route(intercept, effectiveRequest);
        }
        catch (RuntimeException e) {
            if (isStatementSubmission(request)) {
                // beforeRoute let the submission through, but it reaches no backend (for example, no healthy one)
                notifySubmitFailed(effectiveRequest, e);
            }
            throw e;
        }
    }

    private RoutingTargetResponse route(InterceptResult intercept, HttpServletRequest effectiveRequest)
    {
        if (intercept.directDestination().isPresent()) {
            RoutingDestination dest = intercept.directDestination().get();
            logRewrite(dest.clusterHost(), effectiveRequest);
            return new RoutingTargetResponse(dest, effectiveRequest);
        }

        Optional<String> queryId = extractQueryIdIfPresent(effectiveRequest, statementPaths, requestAnalyserClientsUseV2Format, requestAnalyserMaxBodySize);
        Optional<String> previousCluster = queryId.isPresent() && intercept.abortNotFoundOnMissingQueryId()
                ? Optional.of(knownBackend(queryId.get()))
                : getPreviousCluster(queryId, effectiveRequest);

        RoutingTargetResponse routingTargetResponse = previousCluster.map(cluster -> {
            String routingGroup = queryId.map(routingManager::findRoutingGroupForQueryId)
                    .orElse(defaultRoutingGroup);
            String externalUrl = queryId.map(routingManager::findExternalUrlForQueryId)
                    .orElse(cluster);
            return new RoutingTargetResponse(
                    new RoutingDestination(routingGroup, cluster, buildUriWithNewCluster(cluster, effectiveRequest), externalUrl),
                    effectiveRequest);
        }).orElseGet(() -> getRoutingTargetResponse(effectiveRequest, intercept.routingGroupOverride()));

        logRewrite(routingTargetResponse.routingDestination().clusterHost(), effectiveRequest);
        return routingTargetResponse;
    }

    private RoutingTargetResponse getRoutingTargetResponse(HttpServletRequest request, Optional<String> routingGroupOverride)
    {
        RoutingSelectorResponse routingDestination = routingGroupOverride.isPresent()
                ? new RoutingSelectorResponse(routingGroupOverride.get())
                : routingGroupSelector.findRoutingDestination(request);
        String user = request.getHeader(USER_HEADER);

        String routingGroup = routingDestination.routingGroup();
        if (isNullOrEmpty(routingGroup)) {
            if (!unmatchedRequestFallbackEnabled && isStatementSubmission(request)) {
                log.debug("Rejecting query submission: it matched no routing rule or routing group header");
                throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST)
                        .type(TEXT_PLAIN_TYPE)
                        .entity("Request did not resolve to a routing group and fallback to the default routing group is disabled")
                        .build());
            }
            routingGroup = defaultRoutingGroup;
        }
        ProxyBackendConfiguration backendConfiguration;
        try {
            backendConfiguration = routingManager.provideBackendConfiguration(routingGroup, user);
        }
        catch (NoHealthyBackendException e) {
            log.debug("Rejecting request for routing group [%s]: %s", routingGroup, e.getMessage());
            throw new WebApplicationException(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .type(TEXT_PLAIN_TYPE)
                    .entity(e.getMessage())
                    .build());
        }
        String clusterHost = backendConfiguration.getProxyTo();
        String externalUrl = backendConfiguration.getExternalUrl();
        // Apply headers from RoutingDestination if there are any
        HttpServletRequest modifiedRequest = request;
        if (!routingDestination.externalHeaders().isEmpty()) {
            modifiedRequest = new HeaderOverrideRequestWrapper(request, routingDestination.externalHeaders());
        }
        return new RoutingTargetResponse(
                new RoutingDestination(routingGroup, clusterHost, buildUriWithNewCluster(clusterHost, request), externalUrl),
                modifiedRequest);
    }

    private boolean isStatementSubmission(HttpServletRequest request)
    {
        String uri = request.getRequestURI();
        if (uri == null || !HttpMethod.POST.equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        for (String statementPath : statementPaths) {
            if (uri.startsWith(statementPath)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The backend of a query this gateway forwarded: 404 when it is unknown (never a default-group backend),
     * 503 when the lookup itself failed, so a client retries instead of losing a running query.
     */
    private String knownBackend(String queryId)
    {
        Optional<String> backend;
        try {
            backend = routingManager.lookupBackendForQueryId(queryId);
        }
        catch (RuntimeException e) {
            log.warn(e, "Looking up the backend of query [%s] failed", queryId);
            throw new WebApplicationException(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .type(TEXT_PLAIN_TYPE)
                    .entity("QUERY_LOOKUP_FAILED：网关暂时查不到这个查询在哪个集群上，请稍后重试")
                    .build());
        }
        return backend.orElseThrow(() -> new WebApplicationException(Response.status(Response.Status.NOT_FOUND)
                .type(TEXT_PLAIN_TYPE)
                .entity("Query not found")
                .build()));
    }

    private void notifySubmitFailed(HttpServletRequest request, RuntimeException failure)
    {
        int status = failure instanceof WebApplicationException e && e.getResponse() != null
                ? e.getResponse().getStatus()
                : Response.Status.INTERNAL_SERVER_ERROR.getStatusCode();
        try {
            interceptor.onQuerySubmitFailed(request, Optional.empty(), status, failure);
        }
        catch (RuntimeException e) {
            log.warn(e, "Interceptor failed handling a submission that was not routed");
        }
    }

    private Optional<String> getPreviousCluster(Optional<String> queryId, HttpServletRequest request)
    {
        if (oauth2RoutingEnabled) {
            Optional<String> oauthBackend = getOAuth2StickyBackend(request);
            if (oauthBackend.isPresent()) {
                return oauthBackend;
            }
        }
        if (queryId.isPresent()) {
            return queryId.map(routingManager::findBackendForQueryId);
        }
        if (cookiesEnabled && request.getCookies() != null) {
            List<GatewayCookie> cookies = Arrays.stream(request.getCookies())
                    .filter(c -> c.getName().startsWith(GatewayCookie.PREFIX))
                    .map(GatewayCookie::fromCookie)
                    .filter(GatewayCookie::isValid)
                    .filter(c -> !isNullOrEmpty(c.getBackend()))
                    .filter(c -> c.matchesRoutingPath(request.getRequestURI()))
                    .sorted()
                    .toList();
            if (!cookies.isEmpty()) {
                return Optional.of(cookies.getFirst().getBackend());
            }
        }
        return Optional.empty();
    }

    /**
     * Pins an in-flight Trino OAuth2 token-exchange request to the coordinator that minted its
     * {@code authId}. Covers all three gateway legs of the handshake — the driver poll, the browser
     * initiate, and the browser callback (keyed by the {@code authIdHash} inside its {@code state}).
     * Returns:
     * <ul>
     *   <li>a present backend: route the request there (the pinned coordinator is active, whatever
     *       its health status in this instance's view);</li>
     *   <li>empty: not a pinnable token-exchange request, or no pin recorded yet on this gateway
     *       (fall through to normal routing; the 401 challenge handler records the pin).</li>
     * </ul>
     * If the pinned coordinator is deactivated or removed from the fleet (see
     * {@link RoutingManager#isBackendActive}), the pin is dropped and the client is forced to
     * re-authenticate, since only the minting coordinator holds the exchange state.
     */
    private Optional<String> getOAuth2StickyBackend(HttpServletRequest request)
    {
        String pinKey = oauth2PinKey(request).orElse(null);
        if (pinKey == null) {
            return Optional.empty();
        }
        String pinnedBackend = oauth2RoutingStore.findBackend(pinKey).orElse(null);
        if (pinnedBackend == null) {
            return Optional.empty();
        }
        if (routingManager.isBackendActive(pinnedBackend)) {
            // Only the minting coordinator can finish the handshake, so route there whatever this
            // instance's health view says
            return Optional.of(pinnedBackend);
        }
        oauth2RoutingStore.removeBackend(pinKey);
        log.warn("OAuth2 pinned backend [%s] is no longer active for [%s]; forcing re-auth",
                pinnedBackend,
                OAuth2RoutingUtils.redactForLog(request.getRequestURI(), request.getQueryString()));
        throw new WebApplicationException(OAuth2RoutingUtils.forceReAuthResponse(request.getRequestURI()));
    }

    /**
     * The pin-store lookup key for an in-flight token-exchange request: from the path for the driver
     * poll ({@code /oauth2/token/{authId}}) and the browser initiate
     * ({@code /oauth2/token/initiate/{authIdHash}}), or from the {@code state} parameter for the
     * browser callback ({@code /oauth2/callback}). Empty for anything else.
     */
    private Optional<String> oauth2PinKey(HttpServletRequest request)
    {
        String path = request.getRequestURI();
        Optional<String> callbackKey = OAuth2RoutingUtils.pinKeyFromCallback(path, request.getQueryString());
        if (callbackKey.isPresent()) {
            return callbackKey;
        }
        return OAuth2RoutingUtils.pinKeyFromRequestPath(path);
    }

    private void logRewrite(String newBackend, HttpServletRequest request)
    {
        if (!log.isInfoEnabled()) {
            return;
        }
        String redactedPath = OAuth2RoutingUtils.redactForLog(request.getRequestURI(), request.getQueryString());
        log.info("Rerouting [%s://%s:%s%s]--> [%s%s]",
                request.getScheme(),
                request.getRemoteHost(),
                request.getServerPort(),
                redactedPath,
                newBackend,
                redactedPath);
    }

    /**
     * The rewrite target for the reroute log line: {@code newBackend} plus the redacted path/query.
     * Unlike {@link ProxyUtils#buildUriWithNewCluster}, it must not carry the real {@code authId},
     * {@code authIdHash} or {@code state}, because a log reader could lift the handshake id from it.
     */
    static String redactedRewriteTarget(String newBackend, HttpServletRequest request)
    {
        return newBackend + OAuth2RoutingUtils.redactForLog(request.getRequestURI(), request.getQueryString());
    }
}
