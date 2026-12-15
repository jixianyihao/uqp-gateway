"""Recognize native aggregate receipts and build read-only, disabled report jobs."""
from hashlib import sha256
from itertools import permutations
import re

from native_ask import _checked_sql, _context, _DIMENSIONS, _METRICS, _SOURCES, _TITLES
from workspace import WorkspaceError, _require


_UNSUPPORTED = "仅支持终端维测问数生成的新品激活量、Top 5 应用或 APR 聚合查询，请重新核对来源"
_INVALID = "请核对报表名称、上海时间、重试次数和异常检查选项"
_DAY = "dt = CAST(current_timestamp AT TIME ZONE 'Asia/Shanghai' AS DATE) - INTERVAL '1' DAY"
_SUNDAY = "week_end = date_trunc('week', CAST(current_timestamp AT TIME ZONE 'Asia/Shanghai' AS DATE)) - INTERVAL '1' DAY"
_OPPO = "LOWER(model) LIKE 'oppo %'"


def detect(sql: str) -> dict:
    """Try only fixed A05 contexts. The entire source must equal an approved SQL shape."""
    _require(type(sql) is str and 0 < len(sql) <= 2048, _UNSUPPORTED)
    dates = re.findall(r"'([0-9]{4}-[0-9]{2}-[0-9]{2})'", sql)
    _require(len(dates) in (0, 2), _UNSUPPORTED)
    for metric in ("activations", "top_apps", "apr"):
        table = "datalake.terminal_ops." + _SOURCES[metric]
        if table not in sql:
            continue
        context = dict(table=table, metric=metric)
        if dates:
            context.update({"from": dates[0], "to": dates[1]})
        if metric == "activations" and "'oppo %'" in sql:
            context["brand"] = "oppo"
        # Validate the calendar dates, including leap days and increasing order.
        _context(context)
        dimensions = _DIMENSIONS[metric]
        lengths = (1,) if metric == "top_apps" else range(len(dimensions) + 1)
        for size in lengths:
            for groups in permutations(dimensions, size):
                try:
                    _checked_sql({"generatedSql": sql}, context, metric, list(groups))
                except WorkspaceError:
                    continue
                brand = context.get("brand", "")
                prefix = "OPPO " if brand else ""
                return dict(metric=metric, title=prefix + _TITLES[metric],
                            period="日报" if metric == "activations" else "周报",
                            formula=prefix + _METRICS[metric][2], sql=sql, table=table,
                            brand=brand, groups=list(groups))
    raise WorkspaceError(_UNSUPPORTED)


def _tasks(report, check):
    # Rebuild from constants and verified dimensions. No source SQL fragment is copied.
    metric, table, groups = report["metric"], report["table"], report["groups"]
    column, expression, _ = _METRICS[metric]
    selection = ", ".join([*groups, f"{expression} AS {column}"])
    invalid = ["device_key IS NULL"]
    if metric == "activations":
        brand = " WHERE " + _OPPO if report["brand"] else ""
        conditions = [f"launch_date = (SELECT MAX(launch_date) FROM {table}{brand})"]
        if brand:
            conditions.append(_OPPO)
        conditions.append(_DAY)
        invalid.append("model IS NULL")
    else:
        conditions = [_SUNDAY]
        invalid.extend(f"{key} IS NULL" for key in groups)
        if metric == "apr":
            invalid.extend(["crashes IS NULL", "anrs IS NULL", "crashes < 0", "anrs < 0"])
    source = f"\nFROM {table}\nWHERE " + "\n  AND ".join(conditions)
    nodes = []
    if check:
        audit = "SELECT COUNT(*) AS invalid_rows" + source + "\n  AND (" + " OR ".join(invalid) + ")"
        nodes.append(("检查异常记录数", audit))
    result = "SELECT " + selection + source
    if groups:
        keys = ", ".join(groups)
        order = keys if metric == "apr" else f"{column} DESC, {keys}"
        result += f"\nGROUP BY {keys}\nORDER BY {order} LIMIT {5 if metric == 'top_apps' else 100}"
    nodes.append((report["title"], result))
    return [dict(name=name, sql=statement, cid="10", catalog="datalake", engine="TRINO", readOnly=True)
            for name, statement in nodes]


def draft(report: dict, spec: dict) -> dict:
    """Regenerate the approved template before every preview, confirmation or readback."""
    _require(type(report) is dict, _UNSUPPORTED)
    verified = detect(report.get("sql"))
    _require(verified == report, _UNSUPPORTED)
    _require(type(spec) is dict and spec.keys() <= {"at", "retries", "check", "name"}, _INVALID)
    at = spec.get("at", "08:00")
    retries = spec.get("retries", 0)
    check = spec.get("check", False)
    name = spec.get("name", verified["title"] + verified["period"])
    _require(type(at) is str and re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", at)
             and type(retries) is int and 0 <= retries <= 5 and type(check) is bool
             and type(name) is str and name == name.strip()
             and re.fullmatch(r"[\u4e00-\u9fffA-Za-z0-9 ·_-]{2,50}", name), _INVALID)
    hour, minute = map(int, at.split(":"))
    daily = verified["metric"] == "activations"
    window = "前一自然日" if daily else "上个完整自然周（周日结束）"
    # Even two identical rolling schedules can originate from different saved query windows.
    digest = sha256(verified["sql"].encode("utf-8")).hexdigest()
    description = f"终端维测 · {window} · {verified['title']}。只读，保持调度关闭。来源 SQL SHA-256 {digest}"
    return dict(name=name, description=description,
                scheduleCron=f"{minute} {hour} * * " + ("*" if daily else "1"),
                timezone="Asia/Shanghai", maxRetries=retries, enabled=False,
                tags=["终端维测", "AresClaw"], tasks=_tasks(verified, check))
