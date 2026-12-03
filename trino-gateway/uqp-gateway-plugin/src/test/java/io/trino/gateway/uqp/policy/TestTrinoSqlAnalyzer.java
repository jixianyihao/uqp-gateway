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

import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.AnalysisResult;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.RawTableRef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestTrinoSqlAnalyzer
{
    private static AnalysisResult analyze(String sql)
    {
        return TrinoSqlAnalyzer.analyze(sql, "lake", "sales");
    }

    private static List<String> tables(AnalysisResult result)
    {
        return result.tables().stream().map(t -> t.catalog() + "." + t.schema() + "." + t.table() + (t.write() ? ":W" : ":R")).toList();
    }

    private static void assertRejected(String sql, String code)
    {
        AnalysisResult result = analyze(sql);
        assertThat(result.ok()).as(sql).isFalse();
        assertThat(result.errorCode()).as(sql).isEqualTo(code);
    }

    @Test
    void mergeIsAWriteOnItsTargetWithOrWithoutAlias()
    {
        // UQP-GW-02: the aliased form is the documented one and must not degrade to a read
        for (String sql : List.of(
                "MERGE INTO lake.finance.ledger t USING (SELECT 1 AS id) s ON t.id = s.id WHEN MATCHED THEN DELETE",
                "MERGE INTO lake.finance.ledger AS t USING lake.finance.staging s ON t.id = s.id WHEN MATCHED THEN UPDATE SET amount = s.amount",
                "MERGE INTO lake.finance.ledger USING lake.finance.staging s ON ledger.id = s.id WHEN NOT MATCHED THEN INSERT VALUES (s.id)")) {
            AnalysisResult result = analyze(sql);
            assertThat(result.ok()).as(sql).isTrue();
            assertThat(result.readOnly()).isFalse();
            assertThat(tables(result)).as(sql).contains("lake.finance.ledger:W");
        }
        assertThat(tables(analyze("MERGE INTO lake.finance.ledger t USING lake.finance.staging s ON t.id = s.id WHEN MATCHED THEN DELETE")))
                .contains("lake.finance.staging:R");
    }

    @Test
    void updateAndDeleteReadTheirSubqueries()
    {
        assertThat(tables(analyze("DELETE FROM orders WHERE id IN (SELECT id FROM lake.hr.salaries)")))
                .contains("lake.sales.orders:W", "lake.hr.salaries:R");
        assertThat(tables(analyze("UPDATE orders SET amount = (SELECT max(amount) FROM lake.hr.salaries)")))
                .contains("lake.sales.orders:W", "lake.hr.salaries:R");
    }

    @Test
    void createTableCannotPointAtExistingFiles()
    {
        // UQP-GW-04
        assertRejected("CREATE TABLE lake.sandbox.x (id bigint) WITH (external_location = 's3a://warehouse/hr.db/salaries/', format = 'ORC')", "UNSUPPORTED_STATEMENT");
        assertRejected("CREATE TABLE lake.sandbox.x WITH (location = 's3://warehouse/hr') AS SELECT 1 AS id", "UNSUPPORTED_STATEMENT");
        assertRejected("CREATE TABLE lake.sandbox.y (LIKE lake.hr.salaries INCLUDING PROPERTIES)", "UNSUPPORTED_STATEMENT");

        AnalysisResult like = analyze("CREATE TABLE lake.sandbox.y (LIKE lake.hr.salaries, note varchar)");
        assertThat(like.ok()).isTrue();
        assertThat(tables(like)).containsExactlyInAnyOrder("lake.sandbox.y:W", "lake.hr.salaries:R");

        AnalysisResult ctas = analyze("CREATE TABLE lake.sandbox.z WITH (format = 'ORC') AS SELECT * FROM lake.hr.salaries");
        assertThat(tables(ctas)).containsExactlyInAnyOrder("lake.sandbox.z:W", "lake.hr.salaries:R");
    }

    @Test
    void inlineSessionAndFunctionsCannotBypassTheGateway()
    {
        // UQP-GW-07
        assertRejected("WITH SESSION query_max_run_time = '7d', resource_overcommit = true SELECT * FROM lake.big.t", "SESSION_PROPERTY_DENIED");
        assertRejected("WITH SESSION query_max_memory = '1PB' SELECT 1", "SESSION_PROPERTY_DENIED");
        assertRejected("WITH FUNCTION meaning() RETURNS bigint RETURN 42 SELECT meaning()", "UNSUPPORTED_STATEMENT");
        AnalysisResult harmless = analyze("WITH SESSION join_distribution_type = 'BROADCAST' SELECT * FROM lake.big.t");
        assertThat(harmless.ok()).isTrue();
        assertThat(tables(harmless)).containsExactly("lake.big.t:R");
    }

    @Test
    void sessionStatements()
    {
        // UQP-GW-29
        assertRejected("SET SESSION query_max_run_time = '2h'", "SESSION_PROPERTY_DENIED");
        assertRejected("SET SESSION uqp_max_result_rows = 1", "SESSION_PROPERTY_DENIED");
        AnalysisResult set = analyze("SET SESSION join_distribution_type = 'BROADCAST'");
        assertThat(set.ok()).isTrue();
        assertThat(set.bypassSlotAndAuthz()).isTrue();
        AnalysisResult reset = analyze("RESET SESSION query_max_run_time");
        assertThat(reset.ok()).isTrue();
        assertThat(reset.statementType()).isEqualTo("RESET_SESSION");
        assertThat(reset.bypassSlotAndAuthz()).isTrue();
    }

    @Test
    void explainAnalyzeIsCheckedAsTheStatementItRuns()
    {
        AnalysisResult result = analyze("EXPLAIN ANALYZE INSERT INTO lake.s.t SELECT * FROM lake.s.src");
        assertThat(result.readOnly()).isFalse();
        assertThat(tables(result)).contains("lake.s.t:W", "lake.s.src:R");
    }

    @Test
    void schemaProbes()
    {
        AnalysisResult info = analyze("SELECT * FROM lake.information_schema.tables");
        assertThat(info.bypassSlotAndAuthz()).isTrue();
        AnalysisResult jdbc = analyze("SELECT * FROM system.jdbc.tables t JOIN system.metadata.catalogs c ON t.table_cat = c.catalog_name");
        assertThat(jdbc.ok()).isTrue();
        assertThat(jdbc.tables()).allMatch(TrinoSqlAnalyzer::isSchemaProbe);
        assertThat(analyze("SELECT * FROM lake.information_schema.tables, lake.s.t").bypassSlotAndAuthz()).isFalse();
        assertThat(TrinoSqlAnalyzer.isSchemaProbe(new RawTableRef("lake", "information_schema", "x", true))).isFalse();
        assertRejected("SELECT * FROM system.runtime.queries", "SYSTEM_TABLE_DENIED");
    }

    @Test
    void unqualifiedNamesNeedASessionCatalogAndSchema()
    {
        AnalysisResult result = TrinoSqlAnalyzer.analyze("SELECT * FROM orders", null, null);
        assertThat(result.ok()).isFalse();
        assertThat(result.errorCode()).isEqualTo("PARSE_INCOMPLETE");
    }

    @Test
    void showCatalogsLikePattern()
    {
        AnalysisResult show = analyze("SHOW CATALOGS LIKE 'c\\_%' ESCAPE '\\'");
        assertThat(show.showCatalogs()).isNotNull();
        assertThat(show.showCatalogs().matches("c_48")).isTrue();
        assertThat(show.showCatalogs().matches("c48")).isFalse();
        assertThat(analyze("SHOW CATALOGS").showCatalogs().matches("anything")).isTrue();
    }
}
