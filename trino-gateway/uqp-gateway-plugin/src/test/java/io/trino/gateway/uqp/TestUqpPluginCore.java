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

import io.trino.gateway.uqp.auth.CidrMatcher;
import io.trino.gateway.uqp.policy.LexicalReadOnlyGuard;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.AnalysisResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestUqpPluginCore
{
    @Test
    void testLexicalReadOnlyGuard()
    {
        assertThat(LexicalReadOnlyGuard.checkReadOnly("SELECT * FROM daily_sales WHERE dt = '2026-11-30'").allowed()).isTrue();
        assertThat(LexicalReadOnlyGuard.checkReadOnly("/* comment */ WITH t AS (SELECT 1) SELECT * FROM t;").allowed()).isTrue();
        assertThat(LexicalReadOnlyGuard.checkReadOnly("-- comment\nSELECT ';' AS semi FROM t").allowed()).isTrue();

        assertThat(LexicalReadOnlyGuard.checkReadOnly("DELETE FROM daily_sales").allowed()).isFalse();
        assertThat(LexicalReadOnlyGuard.checkReadOnly("DROP TABLE orders").allowed()).isFalse();
        assertThat(LexicalReadOnlyGuard.checkReadOnly("SELECT 1; DROP TABLE orders").allowed()).isFalse();
        assertThat(LexicalReadOnlyGuard.checkReadOnly("SELECT * FROM orders INTO OUTFILE '/tmp/x'").allowed()).isFalse();
    }

    @Test
    void testTrinoSqlAnalyzerCteScopeAndSecurityGuards()
    {
        AnalysisResult cte = TrinoSqlAnalyzer.analyze(
                "WITH tmp AS (SELECT * FROM tiny.orders) SELECT * FROM tmp JOIN tiny.customer ON tmp.custkey = customer.custkey",
                "tpch",
                "tiny");
        assertThat(cte.ok()).isTrue();
        assertThat(cte.readOnly()).isTrue();
        assertThat(cte.tables()).extracting(t -> t.catalog() + "." + t.schema() + "." + t.table())
                .containsExactlyInAnyOrder("tpch.tiny.orders", "tpch.tiny.customer");

        AnalysisResult write = TrinoSqlAnalyzer.analyze("INSERT INTO sales.orders SELECT * FROM sales.raw_orders", "lake", "sales");
        assertThat(write.ok()).isTrue();
        assertThat(write.readOnly()).isFalse();
        assertThat(write.tables()).anyMatch(t -> t.write() && t.table().equals("orders"));

        AnalysisResult meta = TrinoSqlAnalyzer.analyze("SELECT * FROM lake.sales.\"orders$snapshots\"", "lake", "sales");
        assertThat(meta.ok()).isFalse();
        assertThat(meta.errorCode()).isEqualTo("METADATA_TABLE_DENIED");

        AnalysisResult call = TrinoSqlAnalyzer.analyze("CALL system.expire_snapshots('sales', 'orders')", "lake", "sales");
        assertThat(call.ok()).isFalse();
        assertThat(call.errorCode()).isEqualTo("UNSUPPORTED_STATEMENT");

        AnalysisResult sysQuery = TrinoSqlAnalyzer.analyze("SELECT * FROM system.runtime.queries", "tpch", "tiny");
        assertThat(sysQuery.ok()).isFalse();
        assertThat(sysQuery.errorCode()).isEqualTo("SYSTEM_TABLE_DENIED");
    }

    @Test
    void testCidrMatcher()
    {
        assertThat(CidrMatcher.matchesAny("10.244.3.15", List.of("10.244.0.0/16"))).isTrue();
        assertThat(CidrMatcher.matchesAny("192.168.1.5", List.of("10.244.0.0/16"))).isFalse();
        assertThat(CidrMatcher.matchesAny("10.20.1.2", List.of("0.0.0.0/0"))).isTrue();
    }
}
