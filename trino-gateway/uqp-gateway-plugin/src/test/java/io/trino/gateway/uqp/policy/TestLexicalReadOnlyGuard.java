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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestLexicalReadOnlyGuard
{
    @Test
    void refusesStatementsThatWriteBehindAReadOnlyHead()
    {
        for (String sql : List.of(
                "EXPLAIN ANALYZE INSERT INTO lake.s.t SELECT 1",
                "explain /* x */ analyze DELETE FROM lake.s.t",
                "EXPLAIN (TYPE IO) ANALYZE SELECT 1",
                "WITH SESSION query_max_run_time = '1d' SELECT 1",
                "WITH FUNCTION f() RETURNS bigint RETURN 1 SELECT f()",
                "WITH x AS (SELECT * FROM src) INSERT INTO t SELECT * FROM x",
                "WITH x AS (SELECT id FROM src) DELETE FROM t WHERE id IN (SELECT id FROM x)",
                "WITH x AS (SELECT 1) UPDATE t SET a = 1",
                "WITH x AS (SELECT 1) REPLACE INTO t SELECT * FROM x",
                "WITH x AS (SELECT 1) LOAD DATA INFILE '/x' INTO TABLE t",
                "WITH x AS (SELECT 1) CALL dangerous_proc()",
                "WITH x AS (SELECT 1) DO SLEEP(10)",
                "WITH x AS (SELECT 1) SET @a = 1",
                "WITH x AS (SELECT 1) LOCK TABLES t WRITE",
                "WITH x AS (SELECT 1) UNLOCK TABLES",
                "WITH x AS (SELECT 1) KILL 1",
                "/* /* */ SELECT 1 */ DROP TABLE prod.users",
                "/* /* */ DELETE FROM t -- */ SELECT 1",
                "/* outer /* inner */ comment */ SELECT 1",
                "/* nested /* unclosed */ SELECT 1",
                "-- comment \\\nDELETE FROM t",
                "SELECT 1 -- trailing \\\r\n; DROP TABLE t",
                "/*!50000 DROP TABLE prod.users */",
                "SELECT /*!50000 1; DROP TABLE x */ 1",
                "# comment\nDROP TABLE prod.users",
                "SELECT(1)INTO OUTFILE '/tmp/pwn'",
                "SELECT 1 INTO DUMPFILE '/tmp/pwn'",
                "SELECT * FROM t FOR UPDATE",
                "SELECT * FROM t FOR SHARE",
                "SELECT * FROM t LOCK IN SHARE MODE",
                "SELECT 1 INTO @x",
                "SELECT 1 INTO@x",
                "SELECT 'unterminated string")) {
            assertThat(LexicalReadOnlyGuard.checkReadOnly(sql).allowed()).as(sql).isFalse();
        }
    }

    @Test
    void allowsReadOnlyQueries()
    {
        for (String sql : List.of(
                "WITH t AS (SELECT 1 AS a) SELECT * FROM t",
                "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3) SELECT * FROM t",
                "WITH t AS (SELECT name FROM s) SELECT INSERT(name, 1, 1, 'x'), REPLACE(name, 'a', 'b') FROM t",
                "WITH t AS (SELECT 'INSERT INTO x' AS note) SELECT note FROM t",
                "/* regular comment */ SELECT status, set_col, for_update FROM t",
                "SELECT 'FOR UPDATE', 'INTO OUTFILE', 'INTO @x' FROM t",
                "# hash leading comment\nSELECT 'it''s fine', 'O\\'Brien', 'trailing\\\\' FROM t",
                "EXPLAIN SELECT * FROM t",
                "EXPLAIN (FORMAT JSON) SELECT * FROM t",
                "DESCRIBE sales.orders",
                "DESC sales.orders",
                "SHOW TABLES",
                "SHOW CREATE TABLE sales.orders",
                "SELECT analyze FROM t")) {
            assertThat(LexicalReadOnlyGuard.checkReadOnly(sql).allowed()).as(sql).isTrue();
        }
    }
}
