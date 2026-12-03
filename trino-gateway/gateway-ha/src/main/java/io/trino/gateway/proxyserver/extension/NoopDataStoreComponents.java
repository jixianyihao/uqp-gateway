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

import io.trino.gateway.ha.config.ProxyBackendConfiguration;
import io.trino.gateway.ha.domain.TableData;
import io.trino.gateway.ha.domain.request.QueryHistoryRequest;
import io.trino.gateway.ha.domain.response.DistributionResponse;
import io.trino.gateway.ha.router.GatewayBackendManager;
import io.trino.gateway.ha.router.OAuth2RoutingStore;
import io.trino.gateway.ha.router.QueryHistoryManager;

import java.util.List;
import java.util.Optional;

/**
 * In-memory no-op implementations bound when {@code dataStore} is omitted in stateless deployments.
 */
public final class NoopDataStoreComponents
{
    private NoopDataStoreComponents() {}

    public static final class NoopGatewayBackendManager
            implements GatewayBackendManager
    {
        @Override
        public List<ProxyBackendConfiguration> getAllBackends()
        {
            return List.of();
        }

        @Override
        public List<ProxyBackendConfiguration> getAllActiveBackends()
        {
            return List.of();
        }

        @Override
        public List<ProxyBackendConfiguration> getActiveDefaultBackends()
        {
            return List.of();
        }

        @Override
        public List<ProxyBackendConfiguration> getActiveBackends(String routingGroup)
        {
            return List.of();
        }

        @Override
        public Optional<ProxyBackendConfiguration> getBackendByName(String name)
        {
            return Optional.empty();
        }

        @Override
        public ProxyBackendConfiguration addBackend(ProxyBackendConfiguration backend)
        {
            throw new UnsupportedOperationException("dataStore is disabled");
        }

        @Override
        public ProxyBackendConfiguration updateBackend(ProxyBackendConfiguration backend)
        {
            throw new UnsupportedOperationException("dataStore is disabled");
        }

        @Override
        public void deactivateBackend(String backendName)
        {
            throw new UnsupportedOperationException("dataStore is disabled");
        }

        @Override
        public void activateBackend(String backendName)
        {
            throw new UnsupportedOperationException("dataStore is disabled");
        }
    }

    public static final class NoopQueryHistoryManager
            implements QueryHistoryManager
    {
        @Override
        public void submitQueryDetail(QueryDetail queryDetail) {}

        @Override
        public List<QueryDetail> fetchQueryHistory(Optional<String> user)
        {
            return List.of();
        }

        @Override
        public String getBackendForQueryId(String queryId)
        {
            return null;
        }

        @Override
        public String getRoutingGroupForQueryId(String queryId)
        {
            return null;
        }

        @Override
        public String getExternalUrlForQueryId(String queryId)
        {
            return null;
        }

        @Override
        public TableData<QueryDetail> findQueryHistory(QueryHistoryRequest query)
        {
            return new TableData<>(List.of(), 0L);
        }

        @Override
        public List<DistributionResponse.LineChart> findDistribution(Long ts)
        {
            return List.of();
        }
    }

    public static final class NoopOAuth2RoutingStore
            implements OAuth2RoutingStore
    {
        @Override
        public boolean setBackend(String pinKey, String backend)
        {
            return false;
        }

        @Override
        public Optional<String> findBackend(String pinKey)
        {
            return Optional.empty();
        }

        @Override
        public void removeBackend(String pinKey) {}
    }
}
