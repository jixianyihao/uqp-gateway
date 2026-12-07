"""Pins statement classification and table extraction per dialect."""
import signal
import time

import pytest

import app

R, W = "READ", "WRITE"


def analyze(dialect, sql, default_schema=""):
    return app.analyze_sql(dialect, sql, default_schema)


def accepted(dialect, sql, default_schema=""):
    result = analyze(dialect, sql, default_schema)
    assert result["ok"], result
    return result


def tables(result):
    return {(t["schema"], t["table"]): t["access"] for t in result["tables"]}


# (dialect, sql, statementType, readOnly, tables)
CLASSIFICATION = [
    # Reads
    ("mysql", "SELECT * FROM sales.orders o JOIN sales.items i ON o.id = i.order_id", "SELECT", True,
     {("sales", "orders"): R, ("sales", "items"): R}),
    ("doris", "SELECT dt, SUM(gmv) FROM daily_sales GROUP BY dt", "SELECT", True, {("", "daily_sales"): R}),
    ("spark", "SELECT region, SUM(revenue) FROM spark_sales GROUP BY region", "SELECT", True, {("", "spark_sales"): R}),
    ("clickhouse", "SELECT * FROM db.events FINAL WHERE a GLOBAL IN (SELECT a FROM db.u)", "SELECT", True,
     {("db", "events"): R, ("db", "u"): R}),
    ("mysql", "SELECT * FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.id = t.id)", "SELECT", True, {("", "t"): R, ("", "u"): R}),
    ("mysql", "SELECT (SELECT max(x) FROM s) FROM t", "SELECT", True, {("", "s"): R, ("", "t"): R}),
    ("mysql", "SELECT * FROM t1 UNION ALL SELECT * FROM t2", "UNION", True, {("", "t1"): R, ("", "t2"): R}),
    ("spark", "SELECT a FROM t1 EXCEPT SELECT a FROM t2", "EXCEPT", True, {("", "t1"): R, ("", "t2"): R}),
    ("mysql", "(SELECT * FROM t)", "SELECT", True, {("", "t"): R}),
    ("mysql", "SELECT 1", "SELECT", True, {}),
    ("mysql", "SELECT 1 FROM DUAL", "SELECT", True, {}),
    ("doris", "SELECT 1 FROM dual", "SELECT", True, {}),
    ("mysql", "SELECT 1 FROM `DUAL`", "SELECT", True, {("", "DUAL"): R}),
    ("mysql", "SELECT * FROM `Sales`.`Orders`", "SELECT", True, {("Sales", "Orders"): R}),
    ("spark", "SELECT * FROM t LATERAL VIEW explode(arr) e AS x", "SELECT", True, {("", "t"): R}),
    ("spark", "SELECT * FROM explode(array(1, 2))", "SELECT", True, {}),
    ("mysql", "SELECT * FROM JSON_TABLE('[1]', '$[*]' COLUMNS (x INT PATH '$')) j", "SELECT", True, {}),
    ("clickhouse", "SELECT * FROM t ARRAY JOIN arr AS a", "SELECT", True, {("", "t"): R}),
    ("spark", "SELECT /*+ BROADCAST(x) */ * FROM t x JOIN u ON x.id = u.id", "SELECT", True, {("", "t"): R, ("", "u"): R}),
    ("mysql", "SELECT * FROM information_schema.tables", "SELECT", True, {("information_schema", "tables"): R}),
    ("mysql", "EXPLAIN SELECT * FROM t", "DESCRIBE", True, {("", "t"): R}),
    ("mysql", "DESCRIBE sales.t", "DESCRIBE", True, {}),
    ("spark", "DESCRIBE EXTENDED sales.t", "DESCRIBE", True, {}),
    ("spark", "DESCRIBE FORMATTED sales.t", "DESCRIBE", True, {}),
    ("spark", "DESCRIBE DATABASE sales", "DESCRIBE", True, {}),
    ("spark", "DESCRIBE FUNCTION f", "DESCRIBE", True, {}),
    ("clickhouse", "DESCRIBE TABLE db.t", "DESCRIBE", True, {}),
    ("mysql", "SHOW TABLES", "SHOW", True, {}),
    ("mysql", "SHOW FULL TABLES FROM sales", "SHOW", True, {}),
    ("mysql", "SHOW TABLE STATUS FROM sales", "SHOW", True, {}),
    ("mysql", "SHOW COLUMNS FROM t", "SHOW", True, {}),
    ("mysql", "SHOW COLUMNS FROM sales.t", "SHOW", True, {}),
    ("mysql", "SHOW COLUMNS FROM t FROM sales", "SHOW", True, {}),
    ("mysql", "SHOW INDEX FROM sales.t", "SHOW", True, {}),
    ("mysql", "SHOW CREATE TABLE sales.t", "SHOW", True, {}),
    ("mysql", "SHOW CREATE VIEW sales.v", "SHOW", True, {}),
    ("mysql", "SHOW VARIABLES LIKE 'x'", "SHOW", True, {}),
    ("mysql", "SHOW GRANTS", "SHOW", True, {}),
    ("doris", "SHOW DATABASES", "SHOW", True, {}),
    ("doris", "SHOW PARTITIONS FROM sales.t", "SHOW", True, {}),
    ("spark", "SHOW TABLES", "SHOW", True, {}),
    ("spark", "SHOW DATABASES", "SHOW", True, {}),
    ("spark", "SHOW PARTITIONS sales.t", "SHOW", True, {}),
    ("spark", "SHOW CREATE TABLE sales.t", "SHOW", True, {}),
    ("clickhouse", "SHOW TABLES", "SHOW", True, {}),
    ("clickhouse", "SHOW DATABASES", "SHOW", True, {}),
    ("clickhouse", "SHOW CREATE TABLE db.t", "SHOW", True, {}),
    # CTEs: a CTE is visible only after its own definition and never inside its own body.
    ("mysql", "WITH orders AS (SELECT * FROM orders WHERE dt = '2026-12-01') SELECT * FROM orders", "SELECT", True,
     {("", "orders"): R}),
    ("spark", "WITH orders AS (SELECT * FROM orders WHERE dt = '2026-12-01') SELECT * FROM orders", "SELECT", True,
     {("", "orders"): R}),
    ("doris", "WITH orders AS (SELECT * FROM orders) SELECT * FROM orders", "SELECT", True, {("", "orders"): R}),
    ("clickhouse", "WITH orders AS (SELECT * FROM orders) SELECT * FROM orders", "SELECT", True, {("", "orders"): R}),
    ("mysql", "SELECT * FROM (WITH orders AS (SELECT 1 AS x) SELECT * FROM orders) a JOIN orders b ON 1 = 1", "SELECT", True,
     {("", "orders"): R}),
    ("mysql", "WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r", "SELECT", True, {}),
    ("mysql", "WITH a AS (SELECT * FROM b), b AS (SELECT 1) SELECT * FROM a", "SELECT", True, {("", "b"): R}),
    ("mysql", "WITH tmp AS (SELECT * FROM sales.orders) SELECT * FROM TMP", "SELECT", True, {("sales", "orders"): R}),
    ("spark", "WITH tmp AS (SELECT * FROM sales.orders) SELECT * FROM TMP", "SELECT", True, {("sales", "orders"): R}),
    ("doris", "WITH tmp AS (SELECT * FROM sales.orders) SELECT * FROM TMP", "SELECT", True, {("sales", "orders"): R}),
    ("clickhouse", "WITH tmp AS (SELECT * FROM sales.orders) SELECT * FROM TMP", "SELECT", True, {("sales", "orders"): R}),
    ("mysql", "WITH a AS (SELECT * FROM src) SELECT * FROM a UNION SELECT * FROM a", "UNION", True, {("", "src"): R}),
    ("mysql", "WITH x AS (SELECT * FROM src) SELECT * FROM t WHERE id IN (SELECT id FROM x)", "SELECT", True,
     {("", "src"): R, ("", "t"): R}),
    ("mysql", "WITH Orders AS (SELECT 1) SELECT * FROM orders", "SELECT", True, {}),
    ("clickhouse", "WITH 1 AS secret SELECT * FROM secret", "SELECT", True, {("", "secret"): R}),
    ("clickhouse", "WITH (SELECT max(a) FROM t) AS m SELECT m FROM u", "SELECT", True, {("", "t"): R, ("", "u"): R}),
    # ClickHouse IN: a WITH name, a value list or a subquery is fine (a bare table name is rejected below).
    ("clickhouse", "WITH (1, 2) AS ids SELECT * FROM t WHERE x IN ids", "SELECT", True, {("", "t"): R}),
    ("clickhouse", "WITH ids AS (SELECT id FROM u) SELECT * FROM t WHERE x IN ids", "SELECT", True,
     {("", "t"): R, ("", "u"): R}),
    ("clickhouse", "SELECT * FROM t WHERE a IN (1, 2) AND b IN tuple(3, 4) AND c IN [5] AND d IN (SELECT d FROM u)",
     "SELECT", True, {("", "t"): R, ("", "u"): R}),
    # Comments every engine reads as comments, like sqlglot does.
    ("mysql", "-- ----------------------------\n-- 日报\n-- ----------------------------\nSELECT * FROM t", "SELECT", True,
     {("", "t"): R}),
    ("mysql", "/* generated by tool --version 1.2 */ SELECT * FROM t -- see --help", "SELECT", True, {("", "t"): R}),
    ("mysql", "SELECT * FROM t -- a\r\nWHERE 1 = 1 # b\r\n--", "SELECT", True, {("", "t"): R}),
    ("mysql", "SELECT * FROM t WHERE name = 'O\\'Brien'", "SELECT", True, {("", "t"): R}),
    ("mysql", "SELECT 'a''b', 'a\\\\' FROM t", "SELECT", True, {("", "t"): R}),
    ("doris", "-- ----------\nSELECT /*+ leading(t) */ * FROM t", "SELECT", True, {("", "t"): R}),
    ("spark", "SELECT * FROM t /* a /* nested */ b */ -- tail", "SELECT", True, {("", "t"): R}),
    ("spark", "SELECT /*+ BROADCAST(u) */ /*+ REPARTITION(2) */ * FROM t JOIN u ON t.id = u.id", "SELECT", True,
     {("", "t"): R, ("", "u"): R}),
    ("clickhouse", "SELECT * FROM t /* a /* nested */ b */ # c\n#! d\n-- e", "SELECT", True, {("", "t"): R}),
    ("clickhouse", "SELECT 4 / 2 FROM t", "SELECT", True, {("", "t"): R}),
    # A quoted name `table` is a plain name; only the bare keyword is the TABLE statement.
    ("mysql", "SELECT `table` FROM `table`", "SELECT", True, {("", "table"): R}),
    ("clickhouse", "SELECT table FROM t", "SELECT", True, {("", "t"): R}),
    # Writes: every write target is WRITE, sources are READ.
    ("mysql", "TRUNCATE TABLE sales.orders", "TRUNCATETABLE", False, {("sales", "orders"): W}),
    ("doris", "TRUNCATE TABLE sales.orders", "TRUNCATETABLE", False, {("sales", "orders"): W}),
    ("spark", "TRUNCATE TABLE sales.orders", "TRUNCATETABLE", False, {("sales", "orders"): W}),
    ("clickhouse", "TRUNCATE TABLE sales.orders", "TRUNCATETABLE", False, {("sales", "orders"): W}),
    ("mysql", "DELETE s FROM pub p JOIN secret s ON 1 = 1", "DELETE", False, {("", "pub"): W, ("", "secret"): W}),
    ("mysql", "DELETE p, s FROM pub p JOIN secret s ON p.id = s.id WHERE p.x = 1", "DELETE", False,
     {("", "pub"): W, ("", "secret"): W}),
    ("mysql", "DELETE t1 FROM t1 LEFT JOIN t2 ON t1.id = t2.id WHERE t2.id IS NULL", "DELETE", False,
     {("", "t1"): W, ("", "t2"): W}),
    ("mysql", "DELETE FROM t WHERE id IN (SELECT id FROM s)", "DELETE", False, {("", "t"): W, ("", "s"): R}),
    ("mysql", "WITH orders AS (SELECT 1) DELETE FROM orders", "DELETE", False, {("", "orders"): W}),
    ("doris", "DELETE FROM t USING t2 WHERE t.id = t2.id", "DELETE", False, {("", "t"): W, ("", "t2"): W}),
    ("spark", "DELETE FROM t WHERE id = 1", "DELETE", False, {("", "t"): W}),
    ("clickhouse", "DELETE FROM t WHERE x = 1", "DELETE", False, {("", "t"): W}),
    ("mysql", "UPDATE pub p JOIN secret s ON 1 = 1 SET s.note = 'x'", "UPDATE", False, {("", "pub"): W, ("", "secret"): W}),
    ("mysql", "UPDATE t SET x = (SELECT max(x) FROM t)", "UPDATE", False, {("", "t"): W}),
    ("mysql", "UPDATE t SET x = (SELECT max(x) FROM s)", "UPDATE", False, {("", "t"): W, ("", "s"): R}),
    ("doris", "UPDATE t1 SET v = t2.v FROM t2 JOIN t3 ON t2.id = t3.id WHERE t1.id = t2.id", "UPDATE", False,
     {("", "t1"): W, ("", "t2"): R, ("", "t3"): R}),
    ("spark", "UPDATE t SET a = 1 WHERE id = 2", "UPDATE", False, {("", "t"): W}),
    ("mysql", "INSERT INTO t SELECT * FROM src", "INSERT", False, {("", "t"): W, ("", "src"): R}),
    ("mysql", "INSERT IGNORE INTO db.t SELECT * FROM t2 JOIN t3 ON t2.id = t3.id", "INSERT", False,
     {("db", "t"): W, ("", "t2"): R, ("", "t3"): R}),
    ("mysql", "INSERT INTO t (a) VALUES (1) ON DUPLICATE KEY UPDATE a = 2", "INSERT", False, {("", "t"): W}),
    ("doris", "INSERT OVERWRITE TABLE t SELECT * FROM src", "INSERT", False, {("", "t"): W, ("", "src"): R}),
    ("spark", "INSERT OVERWRITE TABLE t PARTITION (dt) SELECT * FROM src", "INSERT", False, {("", "t"): W, ("", "src"): R}),
    ("spark", "INSERT INTO t TABLE src", "INSERT", False, {("", "t"): W, ("", "src"): R}),
    ("spark", "WITH x AS (SELECT * FROM src) INSERT INTO t SELECT * FROM x", "INSERT", False, {("", "t"): W, ("", "src"): R}),
    ("clickhouse", "INSERT INTO t VALUES (1)", "INSERT", False, {("", "t"): W}),
    ("spark", "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN UPDATE SET * WHEN NOT MATCHED THEN INSERT *",
     "MERGE", False, {("", "t"): W, ("", "s"): R}),
    ("spark", "MERGE INTO t USING (SELECT * FROM s) x ON t.id = x.id WHEN MATCHED THEN DELETE", "MERGE", False,
     {("", "t"): W, ("", "s"): R}),
    ("spark", "CREATE TABLE t AS SELECT * FROM src", "CREATE", False, {("", "t"): W, ("", "src"): R}),
    ("spark", "CREATE OR REPLACE TABLE t AS SELECT * FROM src", "CREATE", False, {("", "t"): W, ("", "src"): R}),
    ("spark", "CREATE TABLE IF NOT EXISTS t (a INT) USING parquet", "CREATE", False, {("", "t"): W}),
    ("spark", "CREATE VIEW v AS WITH x AS (SELECT * FROM src) SELECT * FROM x", "CREATE", False, {("", "v"): W, ("", "src"): R}),
    ("mysql", "CREATE TABLE t LIKE src", "CREATE", False, {("", "t"): W, ("", "src"): R}),
    ("mysql", "CREATE TABLE t (a INT) ENGINE=InnoDB", "CREATE", False, {("", "t"): W}),
    ("doris", "CREATE TABLE t (a INT) ENGINE=OLAP", "CREATE", False, {("", "t"): W}),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = MergeTree ORDER BY a", "CREATE", False, {("", "t"): W}),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = ReplacingMergeTree ORDER BY a", "CREATE", False, {("", "t"): W}),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = Memory", "CREATE", False, {("", "t"): W}),
    ("clickhouse", "CREATE MATERIALIZED VIEW mv TO dest AS SELECT * FROM src", "CREATE", False,
     {("", "mv"): W, ("", "dest"): W, ("", "src"): R}),
    ("mysql", "DROP TABLE IF EXISTS sales.t", "DROP", False, {("sales", "t"): W}),
    ("clickhouse", "DROP TABLE IF EXISTS db.t", "DROP", False, {("db", "t"): W}),
    ("spark", "DROP VIEW v", "DROP", False, {("", "v"): W}),
    ("mysql", "ALTER TABLE t ADD COLUMN c INT", "ALTER", False, {("", "t"): W}),
    ("mysql", "ALTER TABLE t RENAME TO t2", "ALTER", False, {("", "t"): W, ("", "t2"): W}),
    ("spark", "ALTER VIEW v AS SELECT * FROM src", "ALTER", False, {("", "v"): W, ("", "src"): R}),
    ("spark", "ALTER TABLE t SET TBLPROPERTIES ('a' = 'b')", "ALTER", False, {("", "t"): W}),
]


@pytest.mark.parametrize("dialect,sql,statement_type,read_only,expected", CLASSIFICATION)
def test_classification_and_tables(dialect, sql, statement_type, read_only, expected):
    result = accepted(dialect, sql)
    assert result["statementType"] == statement_type
    assert result["readOnly"] is read_only
    assert tables(result) == expected


def test_default_schema_fills_unqualified_tables():
    result = accepted("mysql", "INSERT INTO t SELECT * FROM other.src JOIN src2 ON 1 = 1", "sales")
    assert tables(result) == {("sales", "t"): W, ("other", "src"): R, ("sales", "src2"): R}


def test_write_dominates_when_a_table_is_also_read():
    result = accepted("mysql", "INSERT INTO t SELECT * FROM t")
    assert tables(result) == {("", "t"): W}


@pytest.mark.parametrize("dialect", ["mysql", "doris", "clickhouse", "spark"])
def test_table_identity_keeps_case_and_identifier_boundaries(dialect):
    result = accepted(dialect, "SELECT * FROM Orders UNION ALL SELECT * FROM orders UNION ALL SELECT * FROM `a.b`.`T`", "Sales")
    assert tables(result) == {("Sales", "Orders"): R, ("Sales", "orders"): R, ("a.b", "T"): R}


# (dialect, sql, errorCode)
REJECTED = [
    # Write forms that are not plain table writes
    ("spark", "INSERT OVERWRITE DIRECTORY '/x' SELECT * FROM src", "UNSUPPORTED_STATEMENT"),
    ("spark", "INSERT OVERWRITE LOCAL DIRECTORY '/x' STORED AS PARQUET SELECT * FROM src", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "INSERT INTO FUNCTION file('a.csv') SELECT * FROM src", "UNSUPPORTED_STATEMENT"),
    ("mysql", "DROP DATABASE sales", "UNSUPPORTED_STATEMENT"),
    ("spark", "DROP DATABASE sales CASCADE", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE DATABASE x", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE INDEX i ON t (c)", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE TEMPORARY TABLE orders AS SELECT * FROM src", "UNSUPPORTED_STATEMENT"),
    ("mysql", "DROP TEMPORARY TABLE t", "UNSUPPORTED_STATEMENT"),
    ("spark", "CREATE TEMPORARY VIEW v AS SELECT * FROM src", "UNSUPPORTED_STATEMENT"),
    ("spark", "CREATE GLOBAL TEMPORARY VIEW v AS SELECT 1", "UNSUPPORTED_STATEMENT"),
    ("mysql", "WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x", "UNSUPPORTED_STATEMENT"),
    ("mysql", "EXPLAIN DELETE FROM t", "UNSUPPORTED_STATEMENT"),
    # Statements that would otherwise read with no table check
    ("mysql", "TABLE secret", "UNSUPPORTED_STATEMENT"),
    ("mysql", "WITH x AS (TABLE secret) SELECT * FROM x", "UNSUPPORTED_STATEMENT"),
    ("spark", "WITH x AS (TABLE secret) SELECT * FROM x", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM (TABLE secret) x", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT (TABLE secret)", "UNSUPPORTED_STATEMENT"),
    ("doris", "SELECT * FROM pub WHERE id = ANY (TABLE secret)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE id IN secret", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE id GLOBAL NOT IN db.secret", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE (id, v) IN ((secret))", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE id IN url('http://x', CSV)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE id IN format(CSV, '1')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT id FROM pub WHERE id IN numbers(10)", "UNSUPPORTED_STATEMENT"),
    # ClickHouse functional IN and external dictionary/join lookup functions (P0-4)
    ("clickhouse", "SELECT notIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT globalIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT globalNotIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT nullIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT notNullIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT globalNullIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT globalNotNullIn(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT inIgnoreSet(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT globalInIgnoreSet(a, secret) FROM pub", "UNSUPPORTED_STATEMENT"),
    # Spark reflection RCE and path-based tables (P0-5, P1-8)
    ("spark", "SELECT reflect('java.lang.Runtime', 'getRuntime')", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT REFLECT('java.lang.Runtime', 'getRuntime') FROM t", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT java_method('java.lang.Runtime', 'getRuntime')", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT * FROM text.`file:///etc/passwd`", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT * FROM parquet.`s3a://bucket/x`", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT * FROM binaryFile.`/etc/passwd`", "UNSUPPORTED_STATEMENT"),
    # DDL external engines, LOCATION, CONNECTION (P0-5)
    ("spark", "CREATE TABLE t (a INT) USING parquet LOCATION 'file:///tmp/x'", "UNSUPPORTED_STATEMENT"),
    ("spark", "CREATE EXTERNAL TABLE t (a INT) USING parquet", "UNSUPPORTED_STATEMENT"),
    ("spark", "CREATE TABLE t (a INT) USING jdbc", "UNSUPPORTED_STATEMENT"),
    ("spark", "CREATE TABLE t (a INT) USING parquet TBLPROPERTIES ('path'='/etc/passwd')", "UNSUPPORTED_STATEMENT"),
    ("spark", "ALTER TABLE t SET LOCATION 'file:///tmp/x'", "UNSUPPORTED_STATEMENT"),
    ("spark", "ALTER TABLE t ADD PARTITION (dt='2026') LOCATION 'file:///tmp/x'", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE TABLE t (a INT) ENGINE=FEDERATED CONNECTION='mysql://u:p@h/db/t'", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE TABLE t (a INT) ENGINE=CSV", "UNSUPPORTED_STATEMENT"),
    ("mysql", "CREATE TABLE t (a INT) CONNECTION='mysql://u:p@h/db/t'", "UNSUPPORTED_STATEMENT"),
    ("doris", "CREATE TABLE t (a INT) ENGINE=ODBC", "UNSUPPORTED_STATEMENT"),
    ("doris", "CREATE EXTERNAL TABLE t (a INT) ENGINE=MYSQL", "UNSUPPORTED_STATEMENT"),
    ("doris", "CREATE TABLE t (a INT) ENGINE=ODBC PROPERTIES ('a'='b')", "PARSE_INCOMPLETE"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = Executable('cat /etc/passwd', TabSeparated)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = URL('http://x', CSV)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = File(CSV)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = MySQL('h:3306', 'db', 't', 'u', 'p')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = S3('http://x')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = Merge(db, '.*')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = Distributed(cluster, db, t2)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "CREATE TABLE t (a Int32) ENGINE = Buffer(db, t2, 16, 10, 100, 10000, 1000000, 10000000, 100000000)", "UNSUPPORTED_STATEMENT"),
    # Locking reads, EXPLAIN ANALYZE, dangerous scalar funcs, hints/SETTINGS, :=, NO_BACKSLASH_ESCAPES (P1-9)
    ("mysql", "SELECT * FROM t FOR UPDATE", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM t FOR SHARE", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM t LOCK IN SHARE MODE", "UNSUPPORTED_STATEMENT"),
    ("mysql", "EXPLAIN ANALYZE SELECT * FROM t", "UNSUPPORTED_STATEMENT"),
    ("doris", "EXPLAIN ANALYZE SELECT * FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT LOAD_FILE('/etc/passwd')", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT GET_LOCK('a', 10)", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT RELEASE_LOCK('a')", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT RELEASE_ALL_LOCKS()", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT IS_FREE_LOCK('a')", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT IS_USED_LOCK('a')", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT SLEEP(5) FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT BENCHMARK(1000000, MD5('a'))", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT /*+ SET_VAR(max_execution_time=0) */ * FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT /*+ MAX_EXECUTION_TIME(0) */ * FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT /*+ BKA(t) */ /*+ SET_VAR(max_execution_time=0) */ * FROM t", "UNSUPPORTED_STATEMENT"),
    ("doris", "SELECT /*+ SET_VAR(query_timeout = 1) */ * FROM t", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM t SETTINGS max_execution_time = 0", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM t UNION ALL SELECT * FROM t2 SETTINGS max_memory_usage = 0", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT @a := 1 FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM t WHERE (@x := id) = 1", "UNSUPPORTED_STATEMENT"),
    # Text the engine splits into code and comments differently from sqlglot
    ("mysql", "SELECT * FROM pub /*!, secret */", "UNSUPPORTED_STATEMENT"),
    ("doris", "SELECT * FROM pub /*!, secret */", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM pub /*M!, secret */", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT 1 --1 UNION SELECT * FROM secret", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM pub /* /* */ , secret -- */", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM t -- x\r.secret", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM t -- x\r.secret", "UNSUPPORTED_STATEMENT"),
    ("spark", "-- note \\\nWITH secret AS (SELECT 1)\nSELECT * FROM secret", "UNSUPPORTED_STATEMENT"),
    ("doris", "-- note \\\nWITH secret AS (SELECT 1)\nSELECT * FROM secret", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT * FROM pub /* /*+ */ , secret -- */", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT /*+ REPARTITION(1) -- */ * FROM pub", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "WITH x AS (SELECT 1 //* */ 2), secret AS (SELECT 1\n) SELECT * FROM secret", "UNSUPPORTED_STATEMENT"),
    # Session, transaction, privilege and maintenance statements
    ("mysql", "SET GLOBAL max_connections = 1", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SET SESSION max_execution_time = 0", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SET autocommit = 0", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SET NAMES latin1", "UNSUPPORTED_STATEMENT"),
    ("mysql", "BEGIN", "UNSUPPORTED_STATEMENT"),
    ("mysql", "START TRANSACTION", "UNSUPPORTED_STATEMENT"),
    ("mysql", "COMMIT", "UNSUPPORTED_STATEMENT"),
    ("mysql", "ROLLBACK", "UNSUPPORTED_STATEMENT"),
    ("mysql", "KILL 123", "UNSUPPORTED_STATEMENT"),
    ("mysql", "KILL QUERY 123", "UNSUPPORTED_STATEMENT"),
    ("mysql", "USE sales", "UNSUPPORTED_STATEMENT"),
    ("spark", "USE sales", "UNSUPPORTED_STATEMENT"),
    ("mysql", "GRANT SELECT ON sales.orders TO x", "UNSUPPORTED_STATEMENT"),
    ("mysql", "COMMENT ON TABLE t IS 'x'", "UNSUPPORTED_STATEMENT"),
    ("mysql", "ANALYZE TABLE t", "UNSUPPORTED_STATEMENT"),
    ("spark", "ANALYZE TABLE t COMPUTE STATISTICS", "UNSUPPORTED_STATEMENT"),
    ("spark", "REFRESH TABLE t", "UNSUPPORTED_STATEMENT"),
    ("spark", "CACHE TABLE t", "UNSUPPORTED_STATEMENT"),
    ("spark", "UNCACHE TABLE t", "UNSUPPORTED_STATEMENT"),
    ("spark", "LOAD DATA INPATH '/x' OVERWRITE INTO TABLE sales.orders", "UNSUPPORTED_STATEMENT"),
    ("spark", "SET spark.sql.shuffle.partitions = 1", "UNSUPPORTED_STATEMENT"),
    ("mysql", "FLUSH TABLES", "UNSUPPORTED_STATEMENT"),
    ("mysql", "VALUES ROW(1, 2)", "UNSUPPORTED_STATEMENT"),
    ("mysql", "LOCK TABLES t READ", "PARSE_INCOMPLETE"),
    ("mysql", "CALL p()", "PARSE_INCOMPLETE"),
    ("mysql", "REPLACE INTO t VALUES (1)", "PARSE_INCOMPLETE"),
    ("spark", "ADD JAR '/x.jar'", "PARSE_INCOMPLETE"),
    ("spark", "CREATE FUNCTION f AS 'x.y' USING JAR 'hdfs:///a.jar'", "PARSE_INCOMPLETE"),
    ("clickhouse", "OPTIMIZE TABLE t FINAL", "PARSE_INCOMPLETE"),
    ("clickhouse", "SYSTEM FLUSH LOGS", "PARSE_INCOMPLETE"),
    ("spark", "SELECT TRANSFORM(a) USING 'cat' AS (b) FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT a INTO @v FROM t", "UNSUPPORTED_STATEMENT"),
    ("mysql", "SELECT * FROM t INTO OUTFILE '/tmp/x'", "PARSE_ERROR"),
    # Catalog prefixes
    ("spark", "SELECT * FROM other_cat.sales.orders", "CATALOG_PREFIX"),
    ("spark", "SELECT * FROM spark_catalog.db.t", "CATALOG_PREFIX"),
    ("mysql", "SELECT * FROM other_cat.sales.orders", "CATALOG_PREFIX"),
    ("doris", "INSERT INTO hive_cat.db.t SELECT 1", "CATALOG_PREFIX"),
    # Table functions that reach other systems
    ("clickhouse", "SELECT * FROM url('http://x', CSV)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM mysql('h:3306', 'db', 't', 'u', 'p')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM file('a.csv')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM s3('http://x/y', 'CSV')", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "SELECT * FROM remote('h', db.t)", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "INSERT INTO t SELECT * FROM url('http://x', CSV)", "UNSUPPORTED_STATEMENT"),
    ("spark", "SELECT * FROM range(10)", "UNSUPPORTED_STATEMENT"),
    # Process lists and system schemas
    ("mysql", "SHOW FULL PROCESSLIST", "SYSTEM_TABLE_DENIED"),
    ("doris", "SHOW PROCESSLIST", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.processlist", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM INFORMATION_SCHEMA.PROCESSLIST", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.innodb_trx", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM performance_schema.threads", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM sys.processlist", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM mysql.user", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM __internal_schema.audit_log", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM information_schema.active_queries", "SYSTEM_TABLE_DENIED"),
    ("clickhouse", "SELECT * FROM system.processes", "SYSTEM_TABLE_DENIED"),
    ("clickhouse", "SELECT query FROM system.query_log", "SYSTEM_TABLE_DENIED"),
    # Expanded system schemas / tables
    ("spark", "SELECT * FROM global_temp.v", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.role_table_grants", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.applicable_roles", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.files", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SELECT * FROM information_schema.innodb_datafiles", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM information_schema.backend_configuration", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM information_schema.workload_group_privileges", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM information_schema.load_jobs", "SYSTEM_TABLE_DENIED"),
    ("doris", "SELECT * FROM information_schema.routine_load_jobs", "SYSTEM_TABLE_DENIED"),
    ("mysql", "SHOW CREATE USER root", "UNSUPPORTED_STATEMENT"),
    ("spark", "SHOW TABLES; DROP TABLE t", "MULTI_STATEMENT"),
    # EXPLAIN is not parsed for Spark and ClickHouse
    ("spark", "EXPLAIN SELECT 1", "UNSUPPORTED_STATEMENT"),
    ("clickhouse", "EXPLAIN SELECT 1", "UNSUPPORTED_STATEMENT"),
    # Multi-statement, empty and malformed input
    ("mysql", "SELECT 1; SELECT 2", "MULTI_STATEMENT"),
    ("mysql", "-- only a comment", "EMPTY_SQL"),
    ("mysql", ";", "EMPTY_SQL"),
    ("mysql", "   ", "EMPTY_SQL"),
    ("mysql", "SELECT 'unterminated", "PARSE_ERROR"),
    ("mysql", "SELECT FROM WHERE", "PARSE_ERROR"),
]


@pytest.mark.parametrize("dialect,sql,code", REJECTED)
def test_rejected(dialect, sql, code):
    result = analyze(dialect, sql)
    assert result["ok"] is False, result
    assert result["errorCode"] == code, result
    assert result["errorMessage"]


def test_system_schema_resolved_from_default_schema():
    result = analyze("mysql", "SELECT * FROM threads", "performance_schema")
    assert result["errorCode"] == "SYSTEM_TABLE_DENIED"
    # SHOW / DESCRIBE metadata browsing stays open without requiring table permissions
    assert tables(accepted("mysql", "SHOW COLUMNS FROM orders", "sales")) == {}
    assert tables(accepted("mysql", "SHOW INDEX FROM orders", "sales")) == {}
    assert tables(accepted("spark", "SHOW TABLES", "sales")) == {}
    assert tables(accepted("clickhouse", "DESCRIBE TABLE db.orders", "sales")) == {}


def test_comments_that_mysql_also_ignores_are_accepted():
    sql = "/* header */ SELECT a -- trailing note\nFROM t # hash comment\nWHERE b = 'x--y /*! not code */'"
    assert tables(accepted("mysql", sql)) == {("", "t"): R}
    assert tables(accepted("spark", "SELECT * FROM pub /*!, secret */")) == {("", "pub"): R}


def test_string_literals_do_not_trigger_comment_rules():
    result = accepted("mysql", "SELECT N'a--b', X'2D2D', 'c/*!d', 'e/* /* */' FROM t")
    assert tables(result) == {("", "t"): R}


@pytest.mark.parametrize("dialect", ["postgres", "tsql", "trino", "", "MYSQLX"])
def test_unknown_dialect_is_rejected(dialect):
    assert analyze(dialect, "SELECT 1")["errorCode"] == "UNSUPPORTED_DIALECT"


def test_dialect_name_is_case_insensitive():
    assert accepted("MySQL", "SELECT 1")["statementType"] == "SELECT"


def test_sql_over_512kb_is_rejected():
    assert analyze("mysql", "SELECT '" + "x" * (512 * 1024) + "'")["errorCode"] == "SQL_TOO_LONG"


def in_list(n):
    return "SELECT * FROM t WHERE id IN (" + ",".join(str(100000 + i) for i in range(n)) + ")"


def test_ast_node_cap(monkeypatch):
    # This statement has nine nodes before the literals in the IN list.
    monkeypatch.setattr(app, "MAX_AST_NODES", 10)
    assert accepted("mysql", in_list(1))["tables"] == [{"schema": "", "table": "t", "access": R}]
    assert analyze("mysql", in_list(2))["errorCode"] == "SQL_TOO_COMPLEX"


def test_token_cap_rejects_before_parsing():
    # 40,000 tokens: rejected by the token count, deterministically and well within the CPU budget.
    result = analyze("mysql", in_list(20_000))
    assert result["errorCode"] == "SQL_TOO_COMPLEX"
    assert "retryable" not in result


def test_deep_nesting_is_rejected_not_crashing():
    assert analyze("mysql", "SELECT " + "(" * 400 + "1" + ")" * 400)["errorCode"] == "SQL_TOO_COMPLEX"


def test_cpu_budget_timeout_is_retryable(monkeypatch):
    monkeypatch.setattr(app, "CPU_BUDGET_BASE_SECONDS", 0.001)
    monkeypatch.setattr(app, "CPU_BUDGET_SECONDS_PER_KB", 0.0)
    result = analyze("mysql", in_list(5_000))
    assert result == {"ok": False, "errorCode": "PARSE_TIMEOUT", "errorMessage": result["errorMessage"], "retryable": True}


def test_cpu_budget_ignores_wall_clock_waiting(monkeypatch):
    # Time spent off-CPU (throttled, or waiting for another worker) must not count.
    def slow_but_idle(dialect, sql, default_schema):
        time.sleep(0.6)
        return {"ok": True, "statementType": "SELECT", "readOnly": True, "tables": []}

    monkeypatch.setattr(app, "_analyze", slow_but_idle)
    assert analyze("mysql", "SELECT 1")["ok"] is True


def test_cpu_budget_scales_with_sql_size(monkeypatch):
    seen = []

    def record_budget(seconds, work):
        seen.append(seconds)
        return work()

    monkeypatch.setattr(app, "_with_cpu_budget", record_budget)
    analyze("mysql", "SELECT 1")
    analyze("mysql", "SELECT '" + "x" * (500 * 1024) + "'")
    assert seen[0] == pytest.approx(0.4, abs=0.01)
    assert seen[1] > 1.3


def test_timer_and_handler_are_restored():
    previous = signal.getsignal(signal.SIGPROF)
    accepted("mysql", "SELECT * FROM t")
    analyze("mysql", "SELECT FROM WHERE")
    assert signal.getitimer(signal.ITIMER_PROF) == (0.0, 0.0)
    assert signal.getsignal(signal.SIGPROF) is previous
