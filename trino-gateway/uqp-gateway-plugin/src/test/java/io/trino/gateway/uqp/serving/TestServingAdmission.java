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
package io.trino.gateway.uqp.serving;

import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingGuardRule;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.serving.ServingAdmission.Refusal;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class TestServingAdmission
{
    private static final ServingGuardRule RULE = new ServingGuardRule(15, 10_000L, 20_971_520L, 16);

    @Test
    void theGuardRuleBecomesSessionLimitsPerEngine()
    {
        // C5: row and byte caps only for database adapters; Trino only its run-time limit
        assertThat(ServingAdmission.sessionLimits(EngineType.MYSQL, RULE, 15)).containsExactly(
                Map.entry("query_max_run_time", "15s"),
                Map.entry("uqp_max_result_rows", "10000"),
                Map.entry("uqp_max_result_bytes", "20971520"),
                Map.entry("uqp_max_concurrency_per_instance", "16"));
        assertThat(ServingAdmission.sessionLimits(EngineType.CLICKHOUSE, RULE, 15)).containsKeys("uqp_max_result_rows", "uqp_max_result_bytes");
        assertThat(ServingAdmission.sessionLimits(EngineType.SPARK, RULE, 15)).containsExactly(
                Map.entry("query_max_run_time", "15s"),
                Map.entry("uqp_max_concurrency_per_instance", "16"));
        assertThat(ServingAdmission.sessionLimits(EngineType.TRINO, RULE, 7)).containsExactly(Map.entry("query_max_run_time", "7s"));
        // A cap that is not set is not sent: the adapter applies its own default
        assertThat(ServingAdmission.sessionLimits(EngineType.MYSQL, new ServingGuardRule(5, null, null, null), 5)).containsExactly(
                Map.entry("query_max_run_time", "5s"));
    }

    @Test
    void theDataSourcesRuleWinsThenTheStarRuleThenTheDefault()
    {
        ServingGuardRule star = new ServingGuardRule(5, 1L, 1L, 1);
        assertThat(ServingAdmission.guardRule(snapshot(Map.of("48", RULE, "*", star)), "48")).isEqualTo(RULE);
        assertThat(ServingAdmission.guardRule(snapshot(Map.of("48", RULE, "*", star)), "49")).isEqualTo(star);
        assertThat(ServingAdmission.guardRule(snapshot(Map.of()), "49")).isEqualTo(ServingAdmission.DEFAULT_GUARD_RULE);
    }

    @Test
    void checksComeBeforeAnyBackendIsPicked()
    {
        HeadlessAdapterDiscovery discovery = mock(HeadlessAdapterDiscovery.class);
        ServingSnapshot snap = snapshot(Map.of());
        assertThat(refusal(snap, null, "SELECT 1", discovery).reason()).isEqualTo("INVALID_CID");
        assertThat(refusal(snap, "77", "SELECT 1", discovery).reason()).isEqualTo("INVALID_CID");
        Refusal denied = refusal(snap, "49", "SELECT 1", discovery);
        assertThat(List.of(denied.reason(), denied.stage(), String.valueOf(denied.httpStatus()))).containsExactly("DATASOURCE_DENIED", "PERMISSION", "403");
        // An account the console granted nothing may use no data source
        Refusal noGrant = catchThrowableOfType(Refusal.class, () -> ServingAdmission.admit(snap, "svc_new", "48", "SELECT 1", null, null, discovery));
        assertThat(noGrant.reason()).isEqualTo("DATASOURCE_DENIED");
        Refusal write = refusal(snap, "48", "UPDATE t SET a = 1", discovery);
        assertThat(List.of(write.reason(), write.stage(), String.valueOf(write.httpStatus()))).containsExactly("READ_ONLY_MODE", "PARSE", "400");
        assertThat(write.errorName()).contains("NOT_SUPPORTED");
        verifyNoInteractions(discovery);
    }

    private static Refusal refusal(ServingSnapshot snap, String cid, String sql, HeadlessAdapterDiscovery discovery)
    {
        return catchThrowableOfType(Refusal.class, () -> ServingAdmission.admit(snap, "svc_web", cid, sql, null, null, discovery));
    }

    private static ServingSnapshot snapshot(Map<String, ServingGuardRule> rules)
    {
        return new ServingSnapshot("v1", List.of("0.0.0.0/0"), Map.of("svc_web", new ServingAccount("ACTIVE", "SERVING")), Set.of(),
                Map.of(), Map.of(),
                Map.of("48", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null), "49", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null)),
                Map.of("svc_web", Set.of("48")),
                rules);
    }
}
