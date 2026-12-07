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
package io.trino.gateway.uqp.policy;

import io.trino.gateway.uqp.policy.SessionProperties.InvalidSessionException;
import io.trino.gateway.uqp.policy.SessionProperties.Property;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSessionProperties
{
    private static List<Property> parse(String... headers)
    {
        return SessionProperties.parse(Collections.enumeration(List.of(headers)));
    }

    @Test
    void readsEveryHeaderAndRefusesForbiddenProperties()
    {
        assertThat(parse("a=1, b=2", "", "c=x%3Dy")).containsExactly(new Property("a", "1"), new Property("b", "2"), new Property("c", "x%3Dy"));
        for (String header : List.of("query_max_run_time=1d", "query_max_total_memory=100GB", "QUERY_MAX_MEMORY_PER_NODE=50GB", "RESOURCE_OVERCOMMIT=true", "uqp_max_result_rows=1", "query%5Fmax%5Frun%5Ftime=1d", "retry_policy=TASK")) {
            assertThatThrownBy(() -> parse("a=1", header)).as(header).isInstanceOf(InvalidSessionException.class);
        }
        assertThatThrownBy(() -> parse("a=1=2")).isInstanceOf(InvalidSessionException.class);
        assertThatThrownBy(() -> parse("=1")).isInstanceOf(InvalidSessionException.class);
        assertThat(SessionProperties.parse(null)).isEmpty();
    }

    @Test
    void theSmallerLimitWinsAndGatewayPropertiesAlwaysWin()
    {
        Map<String, String> gateway = new LinkedHashMap<>();
        gateway.put("query_max_run_time", "120s");
        gateway.put("query_max_cpu_time", "60s");
        gateway.put("query_max_scan_physical_bytes", "1073741824B");
        gateway.put("query_max_memory", "536870912B");

        assertThat(SessionProperties.merge(parse("query_max_cpu_time=30s,query_max_scan_physical_bytes=2GB,query_max_memory=100MB"), gateway))
                .isEqualTo("query_max_cpu_time=30s,query_max_scan_physical_bytes=1073741824B,query_max_memory=100MB,query_max_run_time=120s");
        assertThat(SessionProperties.merge(parse("query_max_cpu_time=1h"), Map.of("query_max_cpu_time", "60s")))
                .isEqualTo("query_max_cpu_time=60s");
        assertThat(SessionProperties.merge(parse("Query_Max_Cpu_Time=1h"), Map.of("query_max_cpu_time", "60s")))
                .isEqualTo("query_max_cpu_time=60s");
        assertThat(SessionProperties.merge(parse("QUERY_MAX_CPU_TIME=15s"), Map.of("query_max_cpu_time", "60s")))
                .isEqualTo("query_max_cpu_time=15s");
        assertThat(SessionProperties.merge(List.of(), Map.of())).isEmpty();
        assertThatThrownBy(() -> SessionProperties.merge(parse("query_max_memory=lots"), Map.of("query_max_memory", "1GB")))
                .isInstanceOf(InvalidSessionException.class);
    }

    @Test
    void inlineSessionPropertiesThatTouchLimitsAreManaged()
    {
        assertThat(SessionProperties.isGatewayManaged("query_max_memory")).isTrue();
        assertThat(SessionProperties.isGatewayManaged("Query_Max_Cpu_Time")).isTrue();
        assertThat(SessionProperties.isGatewayManaged("resource_overcommit")).isTrue();
        assertThat(SessionProperties.isGatewayManaged("join_distribution_type")).isFalse();
        assertThat(SessionProperties.isForbidden("query_max_memory")).isFalse();
    }

    @Test
    void allowsClientLimitsWhenGatewayLeavesThemUnset()
    {
        assertThat(SessionProperties.merge(parse("query_max_memory=2GB,join_distribution_type=BROADCAST"), Map.of("query_max_run_time", "60s")))
                .isEqualTo("query_max_memory=2GB,join_distribution_type=BROADCAST,query_max_run_time=60s");
    }
}
