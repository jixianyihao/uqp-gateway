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

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import io.airlift.log.Logger;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import io.trino.gateway.ha.router.RoutingGroupSelector;
import io.trino.gateway.ha.security.ProxyRequestAuthenticator;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor;
import io.trino.gateway.uqp.api.UqpAuthorizationResource;
import io.trino.gateway.uqp.api.UqpHealthResource;
import io.trino.gateway.uqp.api.UqpPathGuardFilter;
import io.trino.gateway.uqp.api.UqpPlatformResource;
import io.trino.gateway.uqp.api.UqpProxyInterceptor;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAirConfig;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.quota.RedisQuotaManager;
import io.trino.gateway.uqp.routing.TrinoRoutingPolicyAdapter;
import io.trino.gateway.uqp.spi.DefaultAccessAuthorizer;
import io.trino.gateway.uqp.spi.DefaultSsoTokenAuthenticator;
import io.trino.gateway.uqp.spi.KafkaAuditPublisher;
import io.trino.gateway.uqp.spi.UqpSpis.AccessAuthorizer;
import io.trino.gateway.uqp.spi.UqpSpis.AuditPublisher;
import io.trino.gateway.uqp.spi.UqpSpis.TokenAuthenticator;
import jakarta.annotation.Nullable;
import org.jdbi.v3.core.Jdbi;

import java.util.Optional;

import static com.google.inject.multibindings.OptionalBinder.newOptionalBinder;
import static io.airlift.configuration.ConfigBinder.configBinder;
import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static java.util.Objects.requireNonNull;

/**
 * Main Guice entry module loaded via {@code modules: [io.trino.gateway.uqp.UqpGatewayModule]}.
 * Runs as a pure Trino analytic gateway with native Java {@code TrinoSqlAnalyzer} governance.
 */
public class UqpGatewayModule
        extends AbstractModule
{
    private static final Logger log = Logger.get(UqpGatewayModule.class);

    private final HaGatewayConfiguration gatewayConfig;

    public UqpGatewayModule(HaGatewayConfiguration gatewayConfig)
    {
        this.gatewayConfig = requireNonNull(gatewayConfig, "gatewayConfig is null");
    }

    @Override
    protected void configure()
    {
        configBinder(binder()).bindConfig(UqpAirConfig.class);
        newOptionalBinder(binder(), ProxyRequestAuthenticator.class)
                .setBinding()
                .to(UqpForwardJwtSigner.class);

        binder().bind(AuditPublisher.class).to(KafkaAuditPublisher.class).in(Scopes.SINGLETON);

        binder().bind(UqpProxyInterceptor.class).in(Scopes.SINGLETON);
        newOptionalBinder(binder(), ProxyRequestInterceptor.class)
                .setBinding()
                .to(UqpProxyInterceptor.class);

        jaxrsBinder(binder()).bind(UqpPathGuardFilter.class);
        jaxrsBinder(binder()).bind(UqpAuthorizationResource.class);
        jaxrsBinder(binder()).bind(UqpHealthResource.class);
        jaxrsBinder(binder()).bind(UqpPlatformResource.class);
    }

    @Provides
    @Singleton
    public UqpConfig provideUqpConfig(UqpAirConfig airConfig)
    {
        String processForwarded = gatewayConfig.getServerConfig().get("http-server.process-forwarded");
        if (processForwarded != null && "true".equalsIgnoreCase(processForwarded.trim())) {
            log.warn("http-server.process-forwarded=true lets clients choose the source IP used by the network check; set it to false");
        }
        return UqpConfig.from(airConfig);
    }

    @Provides
    @Singleton
    public UqpForwardJwtSigner provideForwardJwtSigner(UqpConfig config)
    {
        return new UqpForwardJwtSigner(config);
    }

    @Provides
    @Singleton
    public KafkaAuditPublisher provideKafkaAuditPublisher(UqpConfig config)
    {
        return new KafkaAuditPublisher(config);
    }

    @Provides
    @Singleton
    @Nullable
    public UqpAnalyticConfigStore provideAnalyticConfigStore(UqpConfig config, Optional<Jdbi> jdbi)
    {
        if (gatewayConfig.getDataStore() == null || jdbi.isEmpty()) {
            return null;
        }
        return new UqpAnalyticConfigStore(jdbi.get(), config);
    }

    @Provides
    @Singleton
    public TokenAuthenticator provideTokenAuthenticator(UqpConfig config)
    {
        return new DefaultSsoTokenAuthenticator(config);
    }

    @Provides
    @Singleton
    @Nullable
    public AccessAuthorizer provideAccessAuthorizer(UqpConfig config, @Nullable UqpAnalyticConfigStore analyticStore)
    {
        if (analyticStore == null) {
            return null;
        }
        return new DefaultAccessAuthorizer(config, analyticStore);
    }

    @Provides
    @Singleton
    public RedisQuotaManager provideRedisQuotaManager(UqpConfig config)
    {
        return new RedisQuotaManager(config);
    }

    @Provides
    @Singleton
    public UqpAuthService provideAuthService(
            UqpConfig config,
            @Nullable UqpAnalyticConfigStore analyticStore,
            TokenAuthenticator tokenAuthenticator,
            AuditPublisher auditPublisher)
    {
        UqpAuthService authService = new UqpAuthService(config, analyticStore, tokenAuthenticator, auditPublisher);
        if (!authService.hasConsolePublicKeys()) {
            throw new IllegalStateException("No console public key (*.pem) in " + config.serviceTokenKeyDir()
                    + "; the analytic gateway cannot authenticate its management API and will not start");
        }
        return authService;
    }

    @Provides
    @Singleton
    public TrinoRoutingPolicyAdapter provideTrinoRoutingPolicyAdapter(UqpConfig config, RoutingGroupSelector routingGroupSelector)
    {
        return new TrinoRoutingPolicyAdapter(config, routingGroupSelector);
    }
}
