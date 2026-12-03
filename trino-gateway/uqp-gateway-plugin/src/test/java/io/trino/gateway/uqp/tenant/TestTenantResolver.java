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
package io.trino.gateway.uqp.tenant;

import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.QueryCeiling;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.trino.gateway.uqp.config.UqpModels.AccountType.PERSON;
import static io.trino.gateway.uqp.config.UqpModels.AccountType.SERVICE;
import static io.trino.gateway.uqp.config.UqpModels.TenantMeta.PUBLIC;
import static io.trino.gateway.uqp.tenant.TenantResolver.resolve;
import static org.assertj.core.api.Assertions.assertThat;

class TestTenantResolver
{
    // D1 > D12 > D123 is one branch of the org chart; D12 belongs to retail, D123 (deeper) to retail_online
    private static final AnalyticSnapshot SNAPSHOT = snapshot(
            Map.of(
                    new TenantMember(TenantMemberKind.DEPT, "D12"), "retail",
                    new TenantMember(TenantMemberKind.DEPT, "D123"), "retail_online",
                    new TenantMember(TenantMemberKind.DEPT, "D2"), "finance",
                    new TenantMember(TenantMemberKind.PERSON, "alice"), "finance",
                    new TenantMember(TenantMemberKind.PERSON, "svc_shared"), "finance"),
            Map.of(
                    "svc_etl_orders", account("svc_etl_orders", "retail"),
                    "svc_shared", account("svc_shared", PUBLIC)));

    @Test
    void aServiceAccountBelongsToItsRegisteredTenant()
    {
        assertThat(resolve(SNAPSHOT, "svc_etl_orders", SERVICE, List.of("D2"))).isEqualTo("retail");
        // PERSON mappings are for people only
        assertThat(resolve(SNAPSHOT, "svc_shared", SERVICE, List.of())).isEqualTo(PUBLIC);
        assertThat(resolve(SNAPSHOT, "svc_unknown", SERVICE, List.of())).isEqualTo(PUBLIC);
    }

    @Test
    void aPersonMappingComesBeforeDepartments()
    {
        assertThat(resolve(SNAPSHOT, "alice", PERSON, List.of("D1", "D12", "D123"))).isEqualTo("finance");
    }

    @Test
    void theDeepestMappedDepartmentWins()
    {
        assertThat(resolve(SNAPSHOT, "bob", PERSON, List.of("D1", "D12", "D123"))).isEqualTo("retail_online");
        // D124 has no mapping of its own, so its parent D12 decides
        assertThat(resolve(SNAPSHOT, "carol", PERSON, List.of("D1", "D12", "D124"))).isEqualTo("retail");
        assertThat(resolve(SNAPSHOT, "dave", PERSON, Arrays.asList("D1", null, " ", "D12"))).isEqualTo("retail");
    }

    @Test
    void aPersonHrDoesNotKnowFollowsTheirPersonMappingElsePublic()
    {
        // LLD 11.2: HR answered 404 (or failed with no earlier answer), so the identity has no deptPath
        assertThat(resolve(SNAPSHOT, "alice", PERSON, List.of())).isEqualTo("finance");
        assertThat(resolve(SNAPSHOT, "alice", PERSON, null)).isEqualTo("finance");
        assertThat(resolve(SNAPSHOT, "erin", PERSON, List.of())).isEqualTo(PUBLIC);
        assertThat(resolve(SNAPSHOT, "erin", PERSON, null)).isEqualTo(PUBLIC);
    }

    @Test
    void everyoneElseIsPublic()
    {
        assertThat(resolve(SNAPSHOT, "erin", PERSON, List.of("D1", "D19"))).isEqualTo(PUBLIC);
        assertThat(resolve(SNAPSHOT, null, PERSON, List.of("D12"))).isEqualTo(PUBLIC);
        // Before the console loads any tenancy everyone is public
        assertThat(resolve(AnalyticSnapshot.EMPTY, "alice", PERSON, List.of("D12"))).isEqualTo(PUBLIC);
        assertThat(resolve(AnalyticSnapshot.EMPTY, "svc_etl_orders", SERVICE, List.of())).isEqualTo(PUBLIC);
    }

    private static ServiceAccountMeta account(String account, String tenant)
    {
        return new ServiceAccountMeta(account, tenant, "APP", account, "D1", List.of("D0", "D1"), "ETL", true);
    }

    private static AnalyticSnapshot snapshot(Map<TenantMember, String> members, Map<String, ServiceAccountMeta> accounts)
    {
        return new AnalyticSnapshot(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                accounts,
                Set.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                List.of(),
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                List.of(),
                Map.of(),
                members,
                QueryCeiling.NONE);
    }
}
