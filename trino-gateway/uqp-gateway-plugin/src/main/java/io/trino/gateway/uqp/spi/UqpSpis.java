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
package io.trino.gateway.uqp.spi;

import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AuthzDecision;
import io.trino.gateway.uqp.config.UqpModels.DataSourceMeta;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The 4 external enterprise integration SPIs of UQP Gateway.
 */
public final class UqpSpis
{
    private UqpSpis() {}

    public record PersonTokenValidation(boolean active, String account, Instant expiresAt) {}

    /** SPI 1: Identity authentication (default: enterprise SSO RFC 7662 introspection). */
    public interface TokenAuthenticator
    {
        PersonTokenValidation validatePersonToken(String rawToken) throws IOException;
    }

    /** SPI 2: Enterprise identity mapping and table-level authorization (default: HR + Authz data roles). */
    public interface AccessAuthorizer
    {
        EnterpriseIdentity resolveIdentity(String account, AccountType accountType, String workload);

        AuthzDecision authorizeTables(EnterpriseIdentity identity, List<TableAccess> tables) throws IOException;
    }

    /** SPI 3: Data source metadata catalog (default: uqp-console self-managed uqp_datasource table). */
    public interface DataSourceCatalog
    {
        Map<String, DataSourceMeta> loadDataSources();
    }

    /** SPI 4: Audit record publisher (default: async Kafka producer). */
    public interface AuditPublisher
    {
        void publish(String topic, String key, Map<String, Object> payload);
    }
}
