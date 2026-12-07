"""
uqp-sql-parser: checks one non-Trino analytic SQL statement (Spark, MySQL, Doris, ClickHouse)
for the analytic gateway and lists the tables it reads and writes.

Fail closed: only the statement shapes listed here pass; everything else is rejected.
Each request runs under a CPU-time budget (ITIMER_PROF), so CPU throttling or a busy
neighbour worker cannot turn a normal statement into a timeout.
"""
import json
import logging
import re
import signal
from typing import Any, Callable

from sqlglot import exp
from sqlglot.dialects.dialect import Dialect
from sqlglot.errors import SqlglotError
from sqlglot.tokens import TokenType

logging.getLogger("sqlglot").setLevel(logging.ERROR)

SUPPORTED_DIALECTS = ("spark", "mysql", "doris", "clickhouse")
MYSQL_FAMILY = ("mysql", "doris")

MAX_SQL_CHARS = 512 * 1024
# The SQL arrives as UTF-8 inside JSON: up to 4 bytes per character plus envelope.
MAX_BODY_BYTES = 4 * MAX_SQL_CHARS + 64 * 1024
MAX_AST_NODES = 10_000
# Checked before parsing; a statement within MAX_AST_NODES never needs this many tokens.
MAX_TOKENS = 3 * MAX_AST_NODES
CPU_BUDGET_BASE_SECONDS = 0.4
CPU_BUDGET_SECONDS_PER_KB = 0.002

READ_QUERIES = (exp.Select, exp.SetOperation)
WRITE_STATEMENTS = (
    exp.Insert, exp.Update, exp.Delete, exp.Merge, exp.Create, exp.Drop, exp.Alter, exp.TruncateTable,
)
WRITABLE_KINDS = ("TABLE", "VIEW")
# Statement nodes allowed only as the root (exp.DML and exp.DDL cover INSERT, UPDATE, DELETE,
# MERGE, COPY and CREATE).
STATEMENT_NODES = (
    exp.DML, exp.DDL, exp.Drop, exp.Alter, exp.TruncateTable, exp.Command, exp.Set, exp.Use,
    exp.Transaction, exp.Commit, exp.Rollback, exp.Kill, exp.Grant, exp.Comment, exp.Analyze,
    exp.Refresh, exp.Cache, exp.Uncache, exp.LoadData, exp.Pragma, exp.Describe, exp.Show,
)
# Write statements whose sources sit outside a nested query: that argument is read, not written.
READ_ARGUMENT = {exp.Insert: "source", exp.Update: "from", exp.Merge: "using"}
# Table functions that only expand the values given to them and read nothing else.
VALUE_TABLE_FUNCTIONS = (exp.Unnest, exp.Explode, exp.JSONTable)
# MySQL / Doris SHOW forms that only browse schema metadata.
ALLOWED_SHOW = frozenset({
    "TABLES", "DATABASES", "SCHEMAS", "COLUMNS", "INDEX", "CREATE TABLE", "CREATE VIEW", "TABLE STATUS",
})
# Schemas holding server internals, accounts or other sessions' SQL.
SYSTEM_SCHEMAS = {
    "mysql": frozenset({"mysql", "performance_schema", "sys"}),
    "doris": frozenset({"mysql", "performance_schema", "sys", "__internal_schema"}),
    "clickhouse": frozenset({"system"}),
    "spark": frozenset({"global_temp"}),
}
# information_schema tables that list other sessions, their SQL, files, routines or account privileges.
SYSTEM_INFORMATION_SCHEMA_TABLES = frozenset({
    "processlist", "innodb_trx", "innodb_locks", "innodb_lock_waits", "active_queries",
    "backend_active_tasks", "optimizer_trace", "profiling", "user_privileges",
    "schema_privileges", "table_privileges", "column_privileges", "user_attributes",
    "administrable_role_authorizations", "applicable_roles", "enabled_roles",
    "role_table_grants", "role_column_grants", "role_routine_grants",
    "files", "innodb_datafiles",
    "backend_configuration", "workload_group_privileges", "load_jobs", "routine_load_jobs",
})
CLICKHOUSE_FORBIDDEN_FUNCS = frozenset({
    "in", "notin", "globalin", "globalnotin",
    "nullin", "notnullin", "globalnullin", "globalnotnullin",
    "inignoreset", "globalinignoreset",
})
CLICKHOUSE_FORBIDDEN_SETTINGS = frozenset({
    "max_execution_time", "max_memory_usage", "max_rows_to_read", "max_bytes_to_read",
    "max_result_rows", "max_result_bytes", "readonly", "allow_ddl",
})
SPARK_FORBIDDEN_FUNCS = frozenset({"reflect", "java_method"})
DANGEROUS_SCALAR_FUNCS = frozenset({
    "load_file", "get_lock", "release_lock", "release_all_locks",
    "is_free_lock", "is_used_lock", "sleep", "benchmark",
})
SAFE_ENGINES = {
    "mysql": frozenset({"INNODB", "MYISAM", "MEMORY"}),
    "doris": frozenset({"OLAP"}),
}
CLICKHOUSE_SAFE_ENGINES = frozenset({"MEMORY", "LOG", "TINYLOG", "STRIPELOG"})
SPARK_SAFE_FORMATS = frozenset({"PARQUET", "ORC", "DELTA", "ICEBERG", "HUDI", "AVRO", "HIVE"})
SPARK_FORBIDDEN_DDL_PROPERTIES = frozenset({"PATH", "LOCATION", "URL", "JDBC_URL", "DRIVER", "DBTABLE"})
_FORBIDDEN_MYSQL_HINT = re.compile(r"\b(?:SET_VAR|MAX_EXECUTION_TIME)\b", re.IGNORECASE)
_ASSIGN_NODE = getattr(exp, "Assign", None)
_EXTERNAL_PROP_TYPES = tuple(
    t for t in (getattr(exp, "ExternalProperty", None), getattr(exp, "StorageHandlerProperty", None))
    if t is not None
)
# sqlglot's whitespace; text between two sqlglot tokens is only this and comments.
_SPACES = " \t\r\n"
_LINE_BREAK = re.compile(r"[\r\n]")
_COMMENT_MARK = re.compile(r"/\*|\*/")


class ParseTimeout(BaseException):
    """Raised by the CPU budget signal; BaseException so library `except Exception` cannot swallow it."""


class Rejected(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


_budget_armed = False


def _on_cpu_budget_exceeded(signum, frame):
    if _budget_armed:
        raise ParseTimeout()


def _with_cpu_budget(seconds: float, work: Callable[[], dict[str, Any]]) -> dict[str, Any]:
    global _budget_armed
    previous = signal.signal(signal.SIGPROF, _on_cpu_budget_exceeded)
    _budget_armed = True
    signal.setitimer(signal.ITIMER_PROF, seconds)
    try:
        return work()
    finally:
        _budget_armed = False
        signal.setitimer(signal.ITIMER_PROF, 0)
        signal.signal(signal.SIGPROF, previous)


def analyze_sql(dialect: str, sql: str, default_schema: str = "") -> dict[str, Any]:
    dialect = (dialect or "").strip().lower()
    if dialect not in SUPPORTED_DIALECTS:
        return _fail("UNSUPPORTED_DIALECT", f"不支持的 SQL 方言：{dialect or '（空）'}，只支持 {'、'.join(SUPPORTED_DIALECTS)}")
    if not sql or not sql.strip():
        return _fail("EMPTY_SQL", "SQL 为空")
    if len(sql) > MAX_SQL_CHARS:
        return _fail("SQL_TOO_LONG", "SQL 超过 512KB 上限")
    budget = CPU_BUDGET_BASE_SECONDS + CPU_BUDGET_SECONDS_PER_KB * len(sql) / 1024
    try:
        return _with_cpu_budget(budget, lambda: _analyze(dialect, sql, default_schema or ""))
    except ParseTimeout:
        return {"ok": False, "errorCode": "PARSE_TIMEOUT", "errorMessage": "SQL 解析超时，请稍后重试", "retryable": True}
    except Rejected as rejected:
        return _fail(rejected.code, rejected.message)
    except RecursionError:
        return _fail("SQL_TOO_COMPLEX", "SQL 嵌套层数过多，超过解析上限")
    except SqlglotError as error:
        return _fail("PARSE_ERROR", _parse_error_message(error))


def _analyze(dialect_name: str, sql: str, default_schema: str) -> dict[str, Any]:
    dialect = Dialect.get_or_raise(dialect_name)
    tokens = dialect.tokenize(sql)
    if len(tokens) > MAX_TOKENS:
        raise _too_complex()
    statements = [s for s in dialect.parser().parse(tokens, sql) if s is not None]
    if not statements:
        raise Rejected("EMPTY_SQL", "SQL 为空")
    if len(statements) > 1:
        raise Rejected("MULTI_STATEMENT", f"一次只能提交一条 SQL，当前有 {len(statements)} 条")
    root = statements[0]
    for count, _ in enumerate(root.walk(), start=1):
        if count > MAX_AST_NODES:
            raise _too_complex()
    # Commands other than read-only SHOW / DESCRIBE are rejected below anyway.
    if not isinstance(root, exp.Command) and _lexers_disagree(dialect_name, sql, tokens):
        raise Rejected("UNSUPPORTED_STATEMENT", "不支持这种注释写法：数据库会把其中一部分当作 SQL 执行或跳过"
                                                "（如 /*! */、嵌套注释、-- 后不带空格、以反斜杠结尾的 -- 注释、//），请改用普通注释")
    keyword = tokens[0].text.upper() if tokens else ""
    statement_type, read_only = _classify(dialect_name, root, keyword, tokens)
    if statement_type in ("SHOW", "DESCRIBE") and isinstance(root, exp.Command):
        return {"ok": True, "statementType": statement_type, "readOnly": True, "tables": []}
    _reject_table_statement(dialect_name, root)
    _reject_nested_statements(root)
    _reject_unsafe_constructs(dialect_name, root, tokens, sql)
    _reject_in_table(dialect_name, root)
    if statement_type in ("SHOW", "DESCRIBE") and keyword != "EXPLAIN":
        return {"ok": True, "statementType": statement_type, "readOnly": True, "tables": []}
    tables = _collect_tables(dialect_name, root, default_schema, not read_only)
    if not read_only and not any(t["access"] == "WRITE" for t in tables):
        raise Rejected("UNSUPPORTED_STATEMENT", "无法确定该写语句的目标表")
    return {"ok": True, "statementType": statement_type, "readOnly": read_only, "tables": tables}


def _classify(dialect: str, root: exp.Expression, keyword: str, tokens: list) -> tuple[str, bool]:
    """Allow-list of statement shapes; returns (statementType, readOnly)."""
    if isinstance(root, exp.Command):
        word = str(root.this or keyword).strip().upper()
        if word in ("SHOW", "DESCRIBE", "DESC"):
            if any(t.token_type == TokenType.SEMICOLON for t in tokens[:-1]):
                raise Rejected("MULTI_STATEMENT", "一次只能提交一条 SQL")
            upper_words = [t.text.upper() for t in tokens if t.token_type != TokenType.SEMICOLON]
            if word == "SHOW" and "PROCESSLIST" in upper_words:
                raise Rejected("SYSTEM_TABLE_DENIED", "禁止查看进程列表")
            if word == "SHOW" and any(upper_words[i:i + 2] == ["CREATE", "USER"] for i in range(len(upper_words) - 1)):
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持 SHOW CREATE USER")
            return ("SHOW" if word == "SHOW" else "DESCRIBE"), True
        if word == "EXPLAIN":
            raise Rejected("UNSUPPORTED_STATEMENT", f"该引擎经网关不支持 {word} 语句")
        raise Rejected("PARSE_INCOMPLETE", f"无法完整解析该语句（{word}），按安全策略拒绝")
    query = root.unnest() if isinstance(root, exp.Subquery) else root
    if isinstance(query, READ_QUERIES):
        return type(query).__name__.upper(), True
    if isinstance(root, exp.Describe):
        style = str(root.args.get("style") or "").upper()
        if style == "ANALYZE" or root.args.get("analyze") or (
                len(tokens) >= 2 and tokens[0].text.upper() == "EXPLAIN" and tokens[1].text.upper() == "ANALYZE"):
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 EXPLAIN ANALYZE 语句")
        if keyword == "EXPLAIN":
            inner = root.this.unnest() if isinstance(root.this, exp.Subquery) else root.this
            if not isinstance(inner, (exp.Table, *READ_QUERIES)):
                raise Rejected("UNSUPPORTED_STATEMENT", "EXPLAIN 只支持表或查询语句")
        return "DESCRIBE", True
    if isinstance(root, exp.Show):
        kind = str(root.this or "").upper()
        if kind == "PROCESSLIST":
            raise Rejected("SYSTEM_TABLE_DENIED", "禁止查看进程列表")
        if kind == "CREATE USER":
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 SHOW CREATE USER")
        return "SHOW", True
    if isinstance(root, WRITE_STATEMENTS):
        _check_write_target(dialect, root)
        return type(root).__name__.upper(), False
    raise Rejected("UNSUPPORTED_STATEMENT", f"不支持经网关执行 {keyword or type(root).__name__.upper()} 语句")


def _check_write_target(dialect: str, root: exp.Expression) -> None:
    name = type(root).__name__.upper()
    if isinstance(root, (exp.Create, exp.Drop, exp.Alter)):
        kind = str(root.args.get("kind") or "").upper()
        if kind not in WRITABLE_KINDS:
            raise Rejected("UNSUPPORTED_STATEMENT", f"不支持经网关执行 {name} {kind}")
    if root.args.get("temporary") or _has_property(root, exp.TemporaryProperty):
        raise Rejected("UNSUPPORTED_STATEMENT", "不支持会话级临时表或临时视图")
    if isinstance(root, (exp.Create, exp.Alter)):
        _check_ddl_properties(dialect, root)
    if isinstance(root, exp.TruncateTable):
        targets = list(root.expressions)
    else:
        target = root.this
        targets = [target.this if isinstance(target, exp.Schema) else target]
    if not targets or not all(isinstance(t, exp.Table) for t in targets):
        raise Rejected("UNSUPPORTED_STATEMENT", "写语句的目标必须是表，不支持写入目录或表函数")


def _check_ddl_properties(dialect: str, root: exp.Expression) -> None:
    for node in root.walk():
        if isinstance(node, exp.LocationProperty) or node.args.get("location") is not None:
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持在 DDL 中指定 LOCATION 外部路径")
        if _EXTERNAL_PROP_TYPES and isinstance(node, _EXTERNAL_PROP_TYPES):
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持创建外部表或自定义存储处理器")
        if isinstance(node, exp.EngineProperty):
            engine = _engine_name(node)
            if dialect in SAFE_ENGINES:
                if engine not in SAFE_ENGINES[dialect]:
                    raise Rejected("UNSUPPORTED_STATEMENT", f"不支持的表引擎：{engine}")
            elif dialect == "clickhouse":
                if not (engine in CLICKHOUSE_SAFE_ENGINES or engine.endswith("MERGETREE")):
                    raise Rejected("UNSUPPORTED_STATEMENT", f"不支持的 ClickHouse 表引擎：{engine}")
            else:
                raise Rejected("UNSUPPORTED_STATEMENT", f"不支持的表引擎：{engine}")
        elif dialect == "spark" and isinstance(node, exp.FileFormatProperty):
            fmt = _expr_name(node.this).upper()
            if fmt not in SPARK_SAFE_FORMATS:
                raise Rejected("UNSUPPORTED_STATEMENT", f"Spark DDL 不支持外部数据源格式：{fmt}")
        elif isinstance(node, exp.Property):
            prop_name = _expr_name(node.this).upper()
            if prop_name == "CONNECTION":
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持在 DDL 中指定 CONNECTION 外部连接属性")
            if dialect == "spark" and prop_name in SPARK_FORBIDDEN_DDL_PROPERTIES:
                raise Rejected("UNSUPPORTED_STATEMENT", f"Spark DDL 不支持外部路径或连接属性：{prop_name}")


def _engine_name(prop: exp.EngineProperty) -> str:
    target = prop.this
    if isinstance(target, (exp.Func, exp.Anonymous)):
        return _function_name(target).strip().upper()
    return _expr_name(target).upper()


def _expr_name(node: Any) -> str:
    if isinstance(node, exp.Expression):
        return node.name.strip()
    return str(node or "").strip()


def _has_property(root: exp.Expression, kind: type) -> bool:
    properties = root.args.get("properties")
    return properties is not None and any(isinstance(p, kind) for p in properties.expressions)


def _reject_table_statement(dialect: str, root: exp.Expression) -> None:
    """MySQL 8 and Spark run `TABLE t` (also inside a CTE or subquery) as SELECT * FROM t;
    sqlglot misreads it as a column or table called "TABLE", which hides t."""
    if dialect == "clickhouse":
        return
    for identifier in root.find_all(exp.Identifier):
        if not identifier.quoted and identifier.name.upper() == "TABLE":
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 TABLE 语句，请改写为 SELECT * FROM 表名；如果 table 是表名或列名，请用反引号括起来")


def _reject_in_table(dialect: str, root: exp.Expression) -> None:
    """ClickHouse reads `x IN t`, `x IN (t)` and `x IN f(...)` as reading table t or table function f."""
    if dialect != "clickhouse":
        return
    for node in root.find_all(exp.In):
        items = node.expressions
        right = node.args.get("field") or (items[0] if len(items) == 1 else None)
        while isinstance(right, exp.Paren):
            right = right.this
        if isinstance(right, exp.Column) and not right.table and _with_name_visible(right, right.name, scalar=True):
            continue  # a WITH entry, not a table
        if isinstance(right, (exp.Column, exp.Dot, exp.Func)) and not isinstance(right, (exp.Struct, exp.Array)):
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 ClickHouse 的 IN 表名或 IN 表函数写法，请改写为 IN (SELECT ... FROM 表名)")


def _reject_unsafe_constructs(dialect: str, root: exp.Expression, tokens: list, sql: str) -> None:
    if root.find(exp.Lock) is not None:
        raise Rejected("UNSUPPORTED_STATEMENT", "不支持加锁查询（FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE）")
    for fn in root.find_all((exp.Func, exp.Anonymous)):
        if isinstance(fn.parent, exp.EngineProperty):
            continue
        name = _function_name(fn).lower()
        if name in DANGEROUS_SCALAR_FUNCS:
            raise Rejected("UNSUPPORTED_STATEMENT", f"不支持危险函数：{_function_name(fn)}")
        if dialect == "spark" and name in SPARK_FORBIDDEN_FUNCS:
            raise Rejected("UNSUPPORTED_STATEMENT", f"Spark 不支持反射函数：{_function_name(fn)}")
        if dialect == "clickhouse" and name in CLICKHOUSE_FORBIDDEN_FUNCS:
            raise Rejected("UNSUPPORTED_STATEMENT", f"ClickHouse 不支持函数：{_function_name(fn)}")
    if dialect == "clickhouse":
        _check_clickhouse_settings(root)
    if dialect in MYSQL_FAMILY:
        for hint in root.find_all(exp.Hint):
            for fn in hint.find_all((exp.Func, exp.Anonymous)):
                if _function_name(fn).upper() in ("SET_VAR", "MAX_EXECUTION_TIME"):
                    raise Rejected("UNSUPPORTED_STATEMENT", f"不支持修改会话或超时参数的优化器 Hint：{_function_name(fn)}")
        position = 0
        for token in [*tokens, None]:
            end = len(sql) if token is None else token.start
            if position < end and _gap_has_forbidden_mysql_hint(sql[position:end]):
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持修改会话或超时参数的优化器 Hint（SET_VAR / MAX_EXECUTION_TIME）")
            if token is None:
                break
            if token.token_type == TokenType.HINT and _FORBIDDEN_MYSQL_HINT.search(sql[token.start:token.end + 1]):
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持修改会话或超时参数的优化器 Hint（SET_VAR / MAX_EXECUTION_TIME）")
            if token.token_type == TokenType.COLON_EQ:
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持 MySQL 用户变量赋值（:=）")
            position = max(position, token.end + 1)
        for query in root.find_all(exp.Query):
            if query.find(exp.SetItem) is not None or query.find(exp.PropertyEQ) is not None or (
                    _ASSIGN_NODE is not None and query.find(_ASSIGN_NODE) is not None):
                raise Rejected("UNSUPPORTED_STATEMENT", "不支持在查询中赋值用户变量（:=）")


def _check_clickhouse_settings(root: exp.Expression) -> None:
    """Allow normal ClickHouse query SETTINGS (e.g. max_threads, max_block_size), blocking only safety-limit overrides."""
    setting_nodes: list[exp.Expression] = []
    if root.args.get("settings"):
        setting_nodes.extend(root.args["settings"])
    for query in root.find_all(exp.Query):
        if query.args.get("settings"):
            setting_nodes.extend(query.args["settings"])
        setting_nodes.extend(query.find_all((exp.SettingsProperty, exp.SetItem)))
    for item in setting_nodes:
        for eq in item.find_all(exp.EQ):
            key = _expr_name(eq.this).lower()
            if key in CLICKHOUSE_FORBIDDEN_SETTINGS:
                raise Rejected("UNSUPPORTED_STATEMENT", f"ClickHouse 查询不允许通过 SETTINGS 修改保护参数：{key}")
        key = _expr_name(item.this).lower() if hasattr(item, "this") else ""
        if key in CLICKHOUSE_FORBIDDEN_SETTINGS:
            raise Rejected("UNSUPPORTED_STATEMENT", f"ClickHouse 查询不允许通过 SETTINGS 修改保护参数：{key}")


def _gap_has_forbidden_mysql_hint(text: str) -> bool:
    i = 0
    while i < len(text):
        if text[i] in _SPACES:
            i += 1
        elif text[i] == "#" or text.startswith("--", i):
            newline = text.find("\n", i)
            if newline < 0:
                return False
            i = newline + 1
        elif text.startswith("/*", i):
            close = text.find("*/", i + 2)
            if close < 0:
                return False
            if text.startswith("/*+", i) and _FORBIDDEN_MYSQL_HINT.search(text[i + 3:close]):
                return True
            i = close + 2
        else:
            i += 1
    return False


def _reject_nested_statements(root: exp.Expression) -> None:
    for node in root.walk():
        if node is root or type(node) is exp.Literal:
            continue
        if isinstance(node, exp.Into):
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 SELECT … INTO")
        if isinstance(node, exp.QueryTransform):
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持 TRANSFORM … USING 外部脚本")
        merge_action = isinstance(root, exp.Merge) and isinstance(node.parent, exp.When) and node.arg_key == "then"
        if isinstance(node, STATEMENT_NODES) and not merge_action:
            raise Rejected("UNSUPPORTED_STATEMENT", "不支持在语句内部嵌套其他语句")


def _collect_tables(dialect: str, root: exp.Expression, default_schema: str, write_statement: bool) -> list[dict[str, str]]:
    read_argument = READ_ARGUMENT.get(type(root))
    read_scope = root.args.get(read_argument) if write_statement and read_argument else None
    delete_target_refs = _delete_target_refs(root) if isinstance(root, exp.Delete) else set()
    access_by_key: dict[tuple[str, str], str] = {}
    for table in root.find_all(exp.Table):
        if id(table) in delete_target_refs or _has_ancestor(table, root, exp.Hint):
            continue
        if not isinstance(table.this, exp.Identifier):
            if isinstance(table.this, VALUE_TABLE_FUNCTIONS):
                continue
            raise Rejected("UNSUPPORTED_STATEMENT", f"不支持在 FROM 中使用表函数：{_function_name(table.this)}")
        if table.args.get("catalog"):
            raise Rejected("CATALOG_PREFIX", f"表名不能带 catalog 前缀：{table.catalog}.{table.db}.{table.name}")
        if dialect == "spark" and ("/" in table.name or ":" in table.name or "/" in table.db or ":" in table.db):
            raise Rejected("UNSUPPORTED_STATEMENT", f"不支持直接按路径访问外部文件表：{table.name}")
        write = write_statement and not _in_read_scope(table, root, read_scope)
        if not write and (_is_cte_reference(table) or _is_dual(dialect, table)):
            continue
        schema = table.db or default_schema
        _check_system_table(dialect, schema, table.name)
        key = (schema, table.name)
        if access_by_key.get(key) != "WRITE":
            access_by_key[key] = "WRITE" if write else "READ"
    return [{"schema": s, "table": t, "access": a} for (s, t), a in sorted(access_by_key.items())]


def _in_read_scope(table: exp.Table, root: exp.Expression, read_scope: exp.Expression | None) -> bool:
    """In a write statement, nested queries, LIKE sources and the statement's source argument are read."""
    node: exp.Expression | None = table
    while node is not None and node is not root:
        if node is read_scope or isinstance(node, (exp.Query, exp.LikeProperty)):
            return True
        node = node.parent
    return False


def _delete_target_refs(delete: exp.Delete) -> set[int]:
    """MySQL `DELETE t1, s FROM ...` names its targets by alias; those entries are not tables."""
    refs = delete.args.get("tables") or []
    if not refs:
        return set()
    names: set[tuple[str, str]] = set()
    for arg in ("this", "using"):
        source = delete.args.get(arg)
        if source is None:
            continue
        for table in source.find_all(exp.Table):
            if _has_ancestor(table, delete, exp.Query):
                continue
            names.add(("", table.name))
            if table.alias:
                names.add(("", table.alias))
            if table.db:
                names.add((table.db, table.name))
    return {id(ref) for ref in refs if (ref.db, ref.name) in names}


def _is_cte_reference(table: exp.Table) -> bool:
    """True if an unqualified table name resolves to a CTE visible at that point."""
    if table.args.get("db") or table.args.get("catalog"):
        return False
    return _with_name_visible(table, table.name, scalar=False)


def _with_name_visible(node: exp.Expression, name: str, scalar: bool) -> bool:
    """True if a WITH entry called `name` is visible at node: non-recursive entries see only
    earlier entries, never themselves. `scalar` also counts ClickHouse `WITH <expr> AS x`."""
    child: exp.Expression = node
    parent = node.parent
    while parent is not None:
        if isinstance(parent, exp.With):
            ctes = list(parent.expressions)
            index = next((i for i, cte in enumerate(ctes) if cte is child), None)
            if index is not None:
                visible = ctes[: index + 1] if parent.args.get("recursive") else ctes[:index]
                if _defines(visible, name, scalar):
                    return True
        else:
            with_clause = parent.args.get("with")
            if isinstance(with_clause, exp.With) and with_clause is not child and _defines(with_clause.expressions, name, scalar):
                return True
        child, parent = parent, parent.parent
    return False


def _defines(ctes: list[exp.Expression], name: str, scalar: bool) -> bool:
    # ClickHouse `WITH <expr> AS x` defines a scalar, not a table.
    target = name.lower()
    return any(isinstance(cte, exp.CTE) and cte.alias.lower() == target and (scalar or not cte.args.get("scalar")) for cte in ctes)


def _is_dual(dialect: str, table: exp.Table) -> bool:
    return (dialect in MYSQL_FAMILY and not table.db and table.name.upper() == "DUAL"
            and not table.this.args.get("quoted"))


def _check_system_table(dialect: str, schema: str, name: str) -> None:
    schema_key = schema.lower()
    if schema_key in SYSTEM_SCHEMAS[dialect] or (
            schema_key == "information_schema" and name.lower() in SYSTEM_INFORMATION_SCHEMA_TABLES):
        raise Rejected("SYSTEM_TABLE_DENIED", f"禁止访问系统表：{schema}.{name}")


def _has_ancestor(node: exp.Expression, root: exp.Expression, kind: type) -> bool:
    parent = node.parent
    while parent is not None and parent is not root:
        if isinstance(parent, kind):
            return True
        parent = parent.parent
    return False


def _lexers_disagree(dialect: str, sql: str, tokens: list) -> bool:
    """True if the engine could split the SQL into code and comments differently from sqlglot:
    it would then run code sqlglot never saw, or skip code (such as a CTE) that sqlglot used.
    The text between two sqlglot tokens is whitespace and comments; the engine must read it so too."""
    position = 0
    for token in [*tokens, None]:
        end = len(sql) if token is None else token.start
        if position < end and not _engine_skips(dialect, sql[position:end], at_end=token is None):
            return True
        if token is None:
            return False
        if token.token_type == TokenType.HINT and not _hint_ends_alike(dialect, sql[token.start:token.end + 1]):
            return True
        if dialect == "clickhouse" and token.token_type == TokenType.SLASH and sql.startswith("/", token.end + 1):
            return True  # ClickHouse reads "//" as a line comment
        position = max(position, token.end + 1)
    return False


def _engine_skips(dialect: str, text: str, at_end: bool) -> bool:
    if dialect in MYSQL_FAMILY:
        # Doris may parse like MySQL (older planner) or like Spark (Nereids): both must agree.
        return _mysql_skips(text, at_end) and not (dialect == "doris" and _continued_line_comment(text))
    if dialect == "spark":
        return _spark_skips(text) and not _continued_line_comment(text)
    return _clickhouse_skips(text, at_end)


def _continued_line_comment(text: str) -> bool:
    """Spark and Doris continue a "--" comment onto the next line when the line ends with a backslash."""
    end = text.find("\\\n")
    while end >= 0:
        if "--" in text[text.rfind("\n", 0, end) + 1:end]:
            return True
        end = text.find("\\\n", end + 2)
    return False


def _mysql_skips(text: str, at_end: bool) -> bool:
    """MySQL: "--" needs a following space or control character, line comments end only at \\n,
    "/*!" runs as code, and a block comment ends at the first */ (no nesting)."""
    i = 0
    while i < len(text):
        if text[i] in _SPACES:
            i += 1
        elif text[i] == "#" or (text.startswith("--", i) and (i + 2 == len(text) or text[i + 2] <= " " or text[i + 2] == "\x7f")):
            newline = text.find("\n", i)
            if newline < 0:
                return at_end
            i = newline + 1
        elif text.startswith("/*", i) and not text.startswith(("/*!", "/*M!"), i):
            close = text.find("*/", i + 2)
            if close < 0:
                return False
            i = close + 2
        else:
            return False
    return True


def _spark_skips(text: str) -> bool:
    """Spark nests block comments, but in Spark 3 a nested "/*+" does not open one."""
    i = 0
    while i < len(text):
        if text[i] in _SPACES:
            i += 1
        elif text.startswith("--", i):
            line_break = _LINE_BREAK.search(text, i)
            i = line_break.start() if line_break else len(text)
        elif text.startswith("/*+", i):
            # A further hint after the first one: Spark reads it as hint tokens up to the first */
            close = text.find("*/", i + 3)
            if close < 0 or not _hint_ends_alike("spark", text[i:close + 2]):
                return False
            i = close + 2
        elif text.startswith("/*", i):
            i = _nested_comment_end(text, i, lambda k: text.startswith("/*", k) and not text.startswith("/*+", k))
            if i < 0:
                return False
        else:
            return False
    return True


def _clickhouse_skips(text: str, at_end: bool) -> bool:
    """ClickHouse: "--", "//", "# " and "#!" comments end only at \\n; block comments nest."""
    i = 0
    while i < len(text):
        if text[i] in _SPACES:
            i += 1
        elif text.startswith(("--", "//", "# ", "#!"), i):
            newline = text.find("\n", i)
            if newline < 0:
                return at_end
            i = newline + 1
        elif text.startswith("/*", i):
            i = _nested_comment_end(text, i, lambda k: text.startswith("/*", k))
            if i < 0:
                return False
        else:
            return False
    return True


def _nested_comment_end(text: str, start: int, opens: Callable[[int], bool]) -> int:
    depth = 1
    for mark in _COMMENT_MARK.finditer(text, start + 2):
        if mark.group() == "*/":
            depth -= 1
            if depth == 0:
                return mark.end()
        elif opens(mark.start()):
            depth += 1
    return -1


def _hint_ends_alike(dialect: str, hint: str) -> bool:
    """sqlglot ends a /*+ hint */ at the first */, as MySQL does. Other engines nest comments or
    read quoted text inside hints, so a hint holding those could end elsewhere."""
    if not hint.endswith("*/"):
        return False
    return dialect == "mysql" or not any(mark in hint[3:-2] for mark in ("/*", "--", "'", '"', "`"))


def _function_name(node: exp.Expression) -> str:
    if isinstance(node, exp.Anonymous):
        return str(node.this)
    if isinstance(node, exp.Func):
        return node.sql_name()
    return type(node).__name__


def _parse_error_message(error: SqlglotError) -> str:
    details = getattr(error, "errors", None) or []
    if details and details[0].get("line"):
        return f"SQL 无法解析（第 {details[0]['line']} 行第 {details[0]['col']} 列附近）"
    return "SQL 无法解析，请检查引号和括号是否成对"


def _too_complex() -> Rejected:
    return Rejected("SQL_TOO_COMPLEX", f"SQL 过于复杂（超过 {MAX_AST_NODES} 个语法节点），请简化或拆分")


def _fail(code: str, message: str) -> dict[str, Any]:
    return {"ok": False, "errorCode": code, "errorMessage": message}


class _BadRequest(Exception):
    def __init__(self, status: str, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


def _read_request(environ) -> dict[str, str]:
    raw_length = environ.get("CONTENT_LENGTH") or ""
    try:
        length = int(raw_length) if raw_length else None
    except ValueError:
        length = -1
    if length is not None and length < 0:
        raise _BadRequest("400 Bad Request", "BAD_REQUEST", "Content-Length 无效")
    if length is not None and length > MAX_BODY_BYTES:
        raise _BadRequest("413 Payload Too Large", "REQUEST_TOO_LARGE", "请求体超过上限")
    raw = environ["wsgi.input"].read(length if length is not None else MAX_BODY_BYTES + 1)
    if len(raw) > MAX_BODY_BYTES:
        raise _BadRequest("413 Payload Too Large", "REQUEST_TOO_LARGE", "请求体超过上限")
    try:
        body = json.loads(raw.decode("utf-8") or "{}")
    except (UnicodeDecodeError, ValueError):
        raise _BadRequest("400 Bad Request", "BAD_REQUEST", "请求体不是合法的 UTF-8 JSON")
    if not isinstance(body, dict):
        raise _BadRequest("400 Bad Request", "BAD_REQUEST", "请求体必须是 JSON 对象")
    fields = {"sql": body.get("sql") or "", "dialect": body.get("dialect") or "", "defaultSchema": body.get("defaultSchema") or ""}
    if not all(isinstance(v, str) for v in fields.values()):
        raise _BadRequest("400 Bad Request", "BAD_REQUEST", "sql、dialect、defaultSchema 必须是字符串")
    return fields


def _http_status(result: dict[str, Any]) -> str:
    code = result.get("errorCode")
    if code == "PARSE_TIMEOUT":
        return "503 Service Unavailable"
    if code == "UNSUPPORTED_DIALECT":
        return "400 Bad Request"
    return "200 OK"


def application(environ, start_response):
    method = environ.get("REQUEST_METHOD", "GET")
    path = environ.get("PATH_INFO", "/")

    def respond(status: str, payload: dict[str, Any]):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        start_response(status, [("Content-Type", "application/json; charset=utf-8"), ("Content-Length", str(len(body)))])
        return [body]

    if method == "GET" and path in ("/livez", "/readyz", "/healthz"):
        return respond("200 OK", {"status": "ok", "service": "uqp-sql-parser"})
    if method != "POST" or path != "/v1/analyze":
        return respond("404 Not Found", _fail("NOT_FOUND", "接口不存在"))
    try:
        request = _read_request(environ)
    except _BadRequest as bad:
        return respond(bad.status, _fail(bad.code, bad.message))
    result = analyze_sql(request["dialect"], request["sql"], request["defaultSchema"])
    return respond(_http_status(result), result)
