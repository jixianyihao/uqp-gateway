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
        // The aliased form is the documented one and must not degrade to a read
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

    @Test
    void genericAstTraversalCoversMatchRecognizeAndTableChildren()
    {
        // PatternRecognitionRelation (MATCH_RECOGNIZE) was previously skipped by DefaultTraversalVisitor
        AnalysisResult matchRecognize = analyze("""
                SELECT * FROM lake.hr.salaries
                MATCH_RECOGNIZE (
                    ORDER BY id
                    MEASURES (SELECT max(v) FROM lake.secret.bonus) AS b
                    PATTERN (A+)
                    DEFINE A AS id > 0
                )
                """);
        assertThat(matchRecognize.ok()).isTrue();
        assertThat(tables(matchRecognize)).containsExactlyInAnyOrder("lake.hr.salaries:R", "lake.secret.bonus:R");

        // Subquery inside Table QueryPeriod (FOR TIMESTAMP AS OF) is also traversed
        AnalysisResult queryPeriod = analyze(
                "SELECT * FROM lake.sales.orders FOR TIMESTAMP AS OF (SELECT max(ts) FROM lake.secret.audit_log)");
        assertThat(queryPeriod.ok()).isTrue();
        assertThat(tables(queryPeriod)).containsExactlyInAnyOrder("lake.sales.orders:R", "lake.secret.audit_log:R");
    }

    @Test
    void nestingDepthPreCheckBlocksDeeplyNestedSqlBeforeParser()
    {
        String deepParens = "SELECT " + "(".repeat(TrinoSqlAnalyzer.MAX_NESTING_DEPTH + 1) + "1" + ")".repeat(TrinoSqlAnalyzer.MAX_NESTING_DEPTH + 1);
        assertRejected(deepParens, "PARSE_INCOMPLETE");

        // Deep parens inside string literals or comments do not count toward nesting depth
        String insideQuotes = "SELECT '" + "(".repeat(TrinoSqlAnalyzer.MAX_NESTING_DEPTH + 50) + "' /* " + "[".repeat(TrinoSqlAnalyzer.MAX_NESTING_DEPTH + 50) + " */";
        assertThat(analyze(insideQuotes).ok()).isTrue();
    }

    @Test
    void showAndDescribeMetadataStatementsAreOpenWithoutTableAuthz()
    {
        for (String sql : List.of(
                "DESCRIBE lake.hr.salaries",
                "DESCRIBE orders",
                "SHOW COLUMNS FROM lake.hr.salaries",
                "SHOW CREATE TABLE lake.hr.salaries",
                "SHOW CREATE VIEW lake.hr.v",
                "SHOW CREATE SCHEMA lake.hr",
                "SHOW SCHEMAS",
                "SHOW SCHEMAS FROM other_cat",
                "SHOW TABLES",
                "SHOW TABLES FROM other_cat.hr",
                "SHOW FUNCTIONS",
                "SHOW SESSION",
                "SHOW BRANCHES FROM TABLE lake.hr.salaries")) {
            AnalysisResult res = TrinoSqlAnalyzer.analyze(sql, null, null);
            assertThat(res.ok()).as(sql).isTrue();
            assertThat(res.readOnly()).as(sql).isTrue();
            assertThat(res.bypassSlotAndAuthz()).as(sql).isTrue();
            assertThat(res.tables()).as(sql).isEmpty();
        }
    }

    @Test
    void statisticsRequireReadAccessToEverySource()
    {
        AnalysisResult simple = analyze("SHOW STATS FOR orders");
        assertThat(simple.readOnly()).isTrue();
        assertThat(simple.bypassSlotAndAuthz()).isFalse();
        assertThat(tables(simple)).containsExactly("lake.sales.orders:R");
        AnalysisResult joined = analyze("SHOW STATS FOR (SELECT * FROM orders JOIN lake.hr.salaries ON true)");
        assertThat(tables(joined)).containsExactlyInAnyOrder("lake.sales.orders:R", "lake.hr.salaries:R");
        assertThat(TrinoSqlAnalyzer.analyze("SHOW STATS FOR orders", null, null).ok()).isFalse();
    }

    @Test
    void trivialLiteralQueryDistinguishesCheapLiteralsFromExpensiveTablelessCompute()
    {
        assertThat(analyze("SELECT 1").trivialLiteralQuery()).isTrue();
        assertThat(analyze("EXPLAIN SELECT 1").trivialLiteralQuery()).isTrue();
        assertThat(analyze("SELECT * FROM UNNEST(ARRAY[1, 2, 3])").trivialLiteralQuery()).isFalse();
        assertThat(analyze("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 10) SELECT * FROM t").trivialLiteralQuery()).isFalse();
        assertThat(analyze("SELECT repeat('a', 100)").trivialLiteralQuery()).isFalse();
        assertThat(analyze("SELECT * FROM (VALUES (1)) a CROSS JOIN (VALUES (2)) b").trivialLiteralQuery()).isFalse();
        assertThat(analyze("SELECT * FROM lake.sales.orders").trivialLiteralQuery()).isFalse();
    }

    @Test
    void lexicalPreChecksIdentifyLocalStatementsAndSystemProbes()
    {
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("USE hive.sales")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("  /* lead */ use hive.sales")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("-- comment\nSHOW /* mid */ CATALOGS LIKE 'h%'")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("SHOW TABLES FROM sales")).isFalse();
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("SELECT * FROM `sales`.`orders`")).isFalse();
        assertThat(TrinoSqlAnalyzer.couldBeLocalUseOrShowCatalogs("/* unclosed comment")).isFalse();

        assertThat(TrinoSqlAnalyzer.couldBeSystemProbe("SELECT * FROM system.jdbc.tables", "c48")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeSystemProbe("SELECT * FROM \"SYSTEM\".\"metadata\".\"tables\"", "c48")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeSystemProbe("SELECT * FROM jdbc.tables", "system")).isTrue();
        assertThat(TrinoSqlAnalyzer.couldBeSystemProbe("SELECT * FROM sales.orders", "c48")).isFalse();
    }

    @Test
    void analyzeCachedReusesResultAndRespectsSessionContext()
    {
        TrinoSqlAnalyzer.clearCacheForTesting();
        long before = TrinoSqlAnalyzer.parseInvocationCountForTesting();

        AnalysisResult r1 = TrinoSqlAnalyzer.analyzeCached("SELECT * FROM orders", "lake", "sales", "h1", 65_536);
        AnalysisResult r2 = TrinoSqlAnalyzer.analyzeCached("SELECT * FROM orders", "lake", "sales", "h1", 65_536);
        assertThat(r2).isSameAs(r1);
        assertThat(TrinoSqlAnalyzer.parseInvocationCountForTesting()).isEqualTo(before + 1);

        // Different session catalog/schema must not share cached result
        AnalysisResult r3 = TrinoSqlAnalyzer.analyzeCached("SELECT * FROM orders", "lake", "hr", "h1", 65_536);
        assertThat(r3.tables().getFirst().schema()).isEqualTo("hr");
        assertThat(TrinoSqlAnalyzer.parseInvocationCountForTesting()).isEqualTo(before + 2);

        // SQL exceeding cache char cap bypasses cache
        TrinoSqlAnalyzer.analyzeCached("SELECT * FROM orders", "lake", "sales", "h1", 5);
        assertThat(TrinoSqlAnalyzer.parseInvocationCountForTesting()).isEqualTo(before + 3);

        // ShowCatalogsInfo.matcher() compiles regex once and matches identically
        TrinoSqlAnalyzer.ShowCatalogsInfo info = new TrinoSqlAnalyzer.ShowCatalogsInfo("hive\\_%", "\\");
        var matcher = info.matcher();
        assertThat(matcher.test("hive_prod")).isTrue();
        assertThat(matcher.test("hivexprod")).isFalse();
    }
}
