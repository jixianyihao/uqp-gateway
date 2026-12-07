package io.trino.cli.bd;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBdSqlText
{
    @Test
    void tablesHintNamesTheTablesOfCommonStatements()
    {
        assertThat(BdSqlText.tablesHint("SELECT a FROM uqp_biz.daily_sales d JOIN shops s ON d.id = s.id")).isEqualTo("uqp_biz.daily_sales,shops");
        assertThat(BdSqlText.tablesHint("insert into Lake.DB.T (a, b) select * from src")).isEqualTo("lake.db.t,src");
        assertThat(BdSqlText.tablesHint("UPDATE t SET a = 1")).isEqualTo("t");
        assertThat(BdSqlText.tablesHint("DELETE FROM `Orders` WHERE id = 1")).isEqualTo("orders");
        assertThat(BdSqlText.tablesHint("MERGE INTO tgt USING src ON tgt.id = src.id WHEN MATCHED THEN DELETE")).isEqualTo("tgt,src");
        // literals, comments, subqueries and table functions are not tables
        assertThat(BdSqlText.tablesHint("SELECT 'from fake' FROM (SELECT * FROM real_t) x -- from comment_t\n/* join other */"))
                .isEqualTo("real_t");
        assertThat(BdSqlText.tablesHint("SELECT * FROM unnest(ARRAY[1, 2]) JOIN f(1) ON true")).isEmpty();
        assertThat(BdSqlText.tablesHint("SELECT * FROM \"Mixed\".\"Case\"")).isEqualTo("mixed.case");
    }

    @Test
    void placeholdersAreSubstitutedAndMissingOnesNamed()
    {
        String sql = "SELECT * FROM t WHERE dt = '${dt}' AND region = '${region}' AND x = '${dt}'";
        assertThat(BdSqlText.placeholders(sql)).containsExactly("dt", "region");
        assertThat(BdSqlText.substitute(sql, Map.of("dt", "2026-11-30", "region", "north$1")))
                .isEqualTo("SELECT * FROM t WHERE dt = '2026-11-30' AND region = 'north$1' AND x = '2026-11-30'");
        assertThatThrownBy(() -> BdSqlText.substitute(sql, Map.of("dt", "x")))
                .hasMessageContaining("region")
                .hasMessageNotContaining("dt、");
    }

    @Test
    void substituteAllowsSafeValuesAndRejectsSqlInjectionTokens()
    {
        assertThat(BdSqlText.substitute("SELECT * FROM ${tbl} WHERE dt = ${dt} AND n = ${n}",
                Map.of("tbl", "uqp_biz.daily_sales", "dt", "'2026-11-30'", "n", "42")))
                .isEqualTo("SELECT * FROM uqp_biz.daily_sales WHERE dt = '2026-11-30' AND n = 42");
        assertThat(BdSqlText.substitute("SELECT * FROM t WHERE note = ${note}",
                Map.of("note", "'it''s ok'")))
                .isEqualTo("SELECT * FROM t WHERE note = 'it''s ok'");

        for (String bad : new String[] {
                "2026-11-30; DROP TABLE t",
                "2026-11-30 -- comment",
                "2026-11-30 /* comment */",
                "2026-11-30 */",
                "2026-11-30\nDROP TABLE t",
                "2026-11-30\rSELECT 1",
                "2026-11-30\0",
                "2026-11-30' OR '1'='1"
        }) {
            assertThatThrownBy(() -> BdSqlText.substitute("SELECT * FROM t WHERE dt = '${dt}'", Map.of("dt", bad)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("dt");
        }
        assertThatThrownBy(() -> BdSqlText.substitute("SELECT * FROM t WHERE dt = ${dt}", Map.of("dt", "'a' OR '1'='1'")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dt");
    }

    @Test
    void hashIgnoresWhitespaceAndTrailingSemicolons()
    {
        assertThat(BdSqlText.hash("SELECT  1\n FROM t;")).isEqualTo(BdSqlText.hash("SELECT 1 FROM t"));
        assertThat(BdSqlText.hash("SELECT 1")).isNotEqualTo(BdSqlText.hash("SELECT 2")).hasSize(64);
    }

    @Test
    void utf8TruncationKeepsWholeCharacters()
    {
        assertThat(BdSqlText.truncateUtf8("ab界", 4)).isEqualTo("ab");
        assertThat(BdSqlText.truncateUtf8("ab界", 5)).isEqualTo("ab界");
    }
}
