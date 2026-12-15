"""One ephemeral Workspace question thread, called under the native Review lock.

Only deterministic aggregate shapes are eligible for the local sidebar.
SQL is reconstructed to verify a receipt, never sent in a request.
"""
from copy import deepcopy
from datetime import date
import math
import re

from workspace import WorkspaceError, _require


_IDENT = r"[a-z_][a-z0-9_]{0,127}"
_DIMENSIONS = {
    "count": ("dt", "model", "os_build", "app"),
    "fingerprint_rate": ("dt", "model", "os_build"),
    "activations": ("model", "dt"),
    "top_apps": ("app",),
    "apr": ("os_build", "app"),
}
_SOURCES = {"activations": "device_activation", "top_apps": "app_weekly", "apr": "app_weekly"}
_METRICS = {
    "fingerprint_rate": ("pct", "SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)", "成功次数合计 ÷ 尝试次数合计 × 100%"),
    "count": ("total_rows", "COUNT(*)", "匹配条件的记录数"),
    "activations": ("activated", "COUNT(DISTINCT device_key)", "最新上市批次在所选日期内的去重激活设备数"),
    "top_apps": ("active", "COUNT(DISTINCT device_key)", "按去重活跃设备数降序排列的前五个应用"),
    "apr": ("affected_pct", "ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / "
            "NULLIF(COUNT(DISTINCT device_key), 0), 2)", "发生崩溃或应用无响应的去重设备数 ÷ 去重活跃设备数 × 100%"),
}
_INVALID = "问数回执与受支持的聚合口径不一致，未展示数据"
_IDENTITY = "请使用启动时的 Workspace 账号、租户与问数空间重新核对"


def _question(text):
    _require(type(text) is str and text.strip() and all(c.isprintable() or c in "\r\n\t" for c in text)
             and len(text.encode("utf-16-le")) <= 4000
             and not re.search(r"(?i)\b(?:select|insert|update|delete|alter|create|drop|merge|truncate|grant|revoke)\s", text)
             and "```" not in text, "请仅提供不超过 2000 字的自然语言问题")
    return text.strip()


def _context(raw):
    _require(type(raw) is dict and raw.keys() <= {"table", "metric", "from", "to", "groupBy", "brand"}, _INVALID)
    metric = raw.get("metric")
    if "metric" in raw:
        _require(type(metric) is str and metric in _METRICS, _INVALID)
    source = ""
    if "table" in raw:
        _require(type(raw["table"]) is str and re.fullmatch(rf"{_IDENT}(?:\.{_IDENT}){{1,2}}", raw["table"]), _INVALID)
        source = raw["table"].rsplit(".", 1)[-1]
        if metric in _SOURCES:
            _require(source == _SOURCES[metric], _INVALID)
        if metric == "fingerprint_rate":
            _require("fingerprint" in source, _INVALID)
    if "brand" in raw:
        _require(metric == "activations" and raw["brand"] == "oppo", _INVALID)
    if "from" in raw or "to" in raw:
        for field in ("from", "to"):
            value = raw.get(field)
            _require(type(value) is str and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value), _INVALID)
            try:
                date.fromisoformat(value)
            except ValueError:
                raise WorkspaceError(_INVALID) from None
        _require(raw["from"] <= raw["to"], _INVALID)
    keys = raw.get("groupBy", [])
    dimensions = _DIMENSIONS[metric or "count"]
    if source == "app_weekly" and metric == "count":
        dimensions = ("os_build", "app")
    _require(type(keys) is list and len(keys) <= len(dimensions)
             and all(key in dimensions for key in keys) and len(keys) == len(set(keys)), _INVALID)
    if "app" in keys and source:
        _require(source == "app_weekly", _INVALID)
    return deepcopy(raw)


def _checked_sql(message, context, metric, groups):
    column, expression, _ = _METRICS[metric]
    selection = ", ".join([*groups, f"{expression} AS {column}"])
    table = context["table"]
    expected = f"SELECT {selection} FROM {table}"
    conditions = []
    if metric == "activations":
        # The latest batch is selected within the brand, then filtered by activation day.
        brand = "LOWER(model) LIKE 'oppo %'" if context.get("brand") else ""
        restriction = f" WHERE {brand}" if brand else ""
        conditions.append(f"launch_date = (SELECT MAX(launch_date) FROM {table}{restriction})")
        if brand:
            conditions.append(brand)
    if "from" in context:
        partition = "week_end" if table.endswith(".app_weekly") else "dt"
        conditions.append(f"{partition} BETWEEN DATE '{context['from']}' AND DATE '{context['to']}'")
    if conditions:
        expected += " WHERE " + " AND ".join(conditions)
    if groups:
        keys = ", ".join(groups)
        order = f"{column} DESC"
        if metric in ("activations", "top_apps"):
            order += f", {keys}"
        elif metric == "apr":
            order = keys
        expected += f" GROUP BY {keys} ORDER BY {order} LIMIT {5 if metric == 'top_apps' else 100}"
    sql = message.get("generatedSql")
    _require(type(sql) is str and len(sql) <= 2048, _INVALID)
    # Spaces within the approved brand pattern are significant.
    compact = re.sub(r"'[^']*'|[ \t\n\r]+", lambda m: m[0] if m[0].startswith("'") else " ", sql)
    _require(compact == expected, _INVALID)
    return sql


def _result(raw, groups, column):
    _require(type(raw) is dict, _INVALID)
    limit = 1 if not groups else 5 if column == "active" else 100
    percentage = column in ("pct", "affected_pct")
    cols, rows = raw.get("columns"), raw.get("rows")
    _require(type(cols) is list and all(type(c) is dict for c in cols)
             and [c.get("name") for c in cols] == [*groups, column]
             and type(rows) is list and len(rows) <= limit, _INVALID)
    values = []
    for row in rows:
        _require(type(row) is list and len(row) == len(cols), _INVALID)
        for value in row[:-1]:
            _require(value is None or (type(value) is str and len(value) <= 128 and value.isprintable())
                     or type(value) is int, _INVALID)
        value = row[-1]
        if type(value) is str and re.fullmatch(r"-?[0-9]{1,38}(?:\.[0-9]{1,38})?", value):
            value = float(value) if "." in value else int(value)
        if percentage:
            _require(value is None or type(value) is int or type(value) is float and math.isfinite(value), _INVALID)
            if column == "affected_pct":
                _require(value is None or 0 <= value <= 100, _INVALID)
        else:
            _require(type(value) is int and value >= 0, _INVALID)
        # The native client parses JSON numbers as JavaScript doubles.
        values.append([str(v) if type(v) is int and abs(v) >= 2**53 else v for v in [*row[:-1], value]])
    total = raw.get("rowCount", len(rows))
    duration = raw.get("durationMs", 0)
    _require(type(total) is int and len(rows) <= total <= limit
             and type(duration) is int and duration >= 0, _INVALID)
    columns = [dict(name=key, type="varchar") for key in groups]
    columns.append(dict(name=column, type="double" if percentage else "bigint"))
    return dict(columns=columns, rows=values, rowCount=total, durationMs=duration,
                truncated=raw.get("truncated") is True or len(rows) < total)


def _view(message, question):
    status = message.get("status")
    view = dict(kind="ask", question=question, status=status)
    if status == "FAILED":
        return dict(view, answerText="本次问数未成功，请在 Workspace 核对数据权限和查询条件。")
    analysis = message.get("analysis")
    _require(type(analysis) is dict and message.get("engineMode") == "SCHEMA_ENGINE", _INVALID)
    context = _context(analysis.get("context"))
    details = dict(context=context)
    if status == "NEEDS_CLARIFICATION":
        choices = analysis.get("choices", [])
        _require(type(choices) is list and len(choices) <= 12, _INVALID)
        details["choices"] = []
        for item in choices:
            _require(type(item) is dict and type(item.get("label")) is str
                     and 0 < len(item["label"]) <= 180 and item["label"].isprintable(), _INVALID)
            details["choices"].append(dict(label=item["label"], question=_question(item.get("question"))))
        return dict(view, answerText="请补充查询条件。", analysis=details)
    metric = context.get("metric")
    groups = context.get("groupBy", [])
    _require(status == "SUCCEEDED" and context.get("table") and metric in _METRICS
             and (metric == "count" or "from" in context)
             and (metric != "top_apps" or groups == ["app"]), _INVALID)
    column, _, formula = _METRICS[metric]
    _require(analysis.get("valueColumn", column) == column, _INVALID)
    details.update(valueColumn=column, formula=("OPPO " if context.get("brand") else "") + formula)
    query_id = analysis.get("queryId")
    if type(query_id) is str and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", query_id):
        details["queryId"] = query_id
    return dict(view, answerText="已核对聚合口径和查询结果。", analysis=details,
                generatedSql=_checked_sql(message, context, metric, groups),
                result=_result(message.get("result"), groups, column))


class Questions:
    def __init__(self, ws, space):
        self.ws, self.space = ws, space
        self.account, self.tenant = ws._account, ws._tenant
        self.confirmed = self.clarifying = None

    def _identity(self):
        session = self.ws._api("session")
        _require(self.account == self.ws._account == session.get("account")
                 and self.tenant == self.ws._tenant == session.get("tenantId"), _IDENTITY)

    def ask(self, body):
        _require(body.keys() <= {"question", "reset"} and type(body.get("reset", False)) is bool,
                 "仅接受问题和可选的重新开始标记")
        question = _question(body.get("question"))
        # Disable open-ended model execution on the server, before any data is read.
        payload = dict(question=question, aggregateOnly=True)
        if body.get("reset"):
            # Even a failed first attempt in the new topic must not revive the old topic.
            self.confirmed = self.clarifying = None
        prior = self.clarifying if self.clarifying is not None else self.confirmed
        if prior:
            payload["context"] = deepcopy(prior)
        with self.ws._lock:
            self._identity()
            message = self.ws._api(f"genie/spaces/{self.space}/ask", payload)
            self._identity()
            _require(message.get("account") == self.account and message.get("tenantId", self.tenant) == self.tenant
                     and message.get("spaceId") == self.space and message.get("question") == question, _IDENTITY)
            view = _view(message, question)
            if view["status"] == "SUCCEEDED":
                self.confirmed = deepcopy(view["analysis"]["context"])
                self.clarifying = None
            elif view["status"] == "NEEDS_CLARIFICATION":
                self.clarifying = deepcopy(view["analysis"]["context"])
            return view
