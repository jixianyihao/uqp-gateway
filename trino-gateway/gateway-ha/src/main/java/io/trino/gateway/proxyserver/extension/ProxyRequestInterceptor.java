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
package io.trino.gateway.proxyserver.extension;

import io.trino.gateway.ha.handler.schema.RoutingDestination;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Hooks a module can bind to govern proxied Trino-protocol traffic.
 * <p>
 * For every statement submission that {@link #beforeRoute} lets through, the core calls exactly one of
 * {@link #onQuerySubmitted} (the backend answered) and {@link #onQuerySubmitFailed} (it did not). Callbacks that can
 * run after the client response completed get a copy of the request whose method, URI, headers and attributes stay
 * readable.
 */
public interface ProxyRequestInterceptor
{
    ProxyRequestInterceptor NOOP = new ProxyRequestInterceptor() {};

    record InterceptResult(
            Optional<RoutingDestination> directDestination,
            Optional<String> routingGroupOverride,
            Map<String, String> headerOverrides,
            Set<String> headersToRemove,
            boolean abortNotFoundOnMissingQueryId)
    {
        public static final InterceptResult PASS = new InterceptResult(Optional.empty(), Optional.empty(), Map.of(), Set.of(), false);

        public InterceptResult
        {
            requireNonNull(directDestination, "directDestination is null");
            requireNonNull(routingGroupOverride, "routingGroupOverride is null");
            headerOverrides = Map.copyOf(requireNonNull(headerOverrides, "headerOverrides is null"));
            headersToRemove = Set.copyOf(requireNonNull(headersToRemove, "headersToRemove is null"));
        }
    }

    default InterceptResult beforeRoute(HttpServletRequest request)
    {
        return InterceptResult.PASS;
    }

    default boolean shouldRecordQueryHistory(RoutingDestination routingDestination)
    {
        return true;
    }

    /**
     * The backend answered a submission. {@code hasNextUri} is {@code Optional.of(false)} when the response is final
     * (a 200 without {@code nextUri}), {@code Optional.of(true)} when the query goes on, and empty when the body
     * could not be read.
     */
    default void onQuerySubmitted(
            HttpServletRequest servletRequest,
            RoutingDestination routingDestination,
            int statusCode,
            Optional<String> queryId,
            Optional<Boolean> hasNextUri) {}

    /**
     * A submission that {@link #beforeRoute} let through never got a backend answer: no healthy backend, a signing or
     * connection failure, or a timeout. {@code statusCode} is what the client was answered.
     */
    default void onQuerySubmitFailed(
            HttpServletRequest servletRequest,
            Optional<RoutingDestination> routingDestination,
            int statusCode,
            Throwable failure) {}

    /**
     * A paging GET, after its first bytes were read. {@code hasNextUri} is definite only for a 200 page:
     * {@code Optional.of(false)} is a final page; any other status gives empty.
     */
    default void onPaginationHeadPeek(String queryId, Optional<Boolean> hasNextUri, int statusCode) {}

    /**
     * The backend answered a heartbeat (HEAD on a {@code nextUri}) with 200.
     */
    default void onQueryHeartbeat(String queryId) {}

    /**
     * The backend confirmed (2xx) a DELETE that cancels the whole query. Partial cancels are not reported.
     */
    default void onQueryCanceled(HttpServletRequest servletRequest, String queryId) {}
}
