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
        // UQP-GW-06
        for (String sql : List.of(
                "EXPLAIN ANALYZE INSERT INTO lake.s.t SELECT 1",
                "explain /* x */ analyze DELETE FROM lake.s.t",
                "EXPLAIN (TYPE IO) ANALYZE SELECT 1",
                "WITH SESSION query_max_run_time = '1d' SELECT 1",
                "WITH FUNCTION f() RETURNS bigint RETURN 1 SELECT f()",
                "WITH x AS (SELECT * FROM src) INSERT INTO t SELECT * FROM x",
                "WITH x AS (SELECT id FROM src) DELETE FROM t WHERE id IN (SELECT id FROM x)",
                "WITH x AS (SELECT 1) UPDATE t SET a = 1")) {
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
                "EXPLAIN SELECT * FROM t",
                "EXPLAIN (FORMAT JSON) SELECT * FROM t",
                "SELECT analyze FROM t")) {
            assertThat(LexicalReadOnlyGuard.checkReadOnly(sql).allowed()).as(sql).isTrue();
        }
    }
}
