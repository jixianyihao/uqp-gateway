"""One ephemeral Workspace question thread, called under the native Review lock.

Only the two deterministic aggregate shapes are eligible for the local sidebar.
SQL is reconstructed to verify a receipt, never sent in a request.
"""
from copy import deepcopy
from datetime import date
import math
import re

from workspace import WorkspaceError, _require


_IDENT = r"[a-z_][a-z0-9_]{0,127}"
_DIMENSIONS = ("dt", "model", "os_build")
_METRICS = {
    "fingerprint_rate": ("pct", "SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)", "成功次数合计 ÷ 尝试次数合计 × 100%"),
    "count": ("total_rows", "COUNT(*)", "匹配条件的记录数"),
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
    _require(type(raw) is dict and raw.keys() <= {"table", "metric", "from", "to", "groupBy"}, _INVALID)
    if "table" in raw:
        _require(type(raw["table"]) is str and re.fullmatch(rf"{_IDENT}(?:\.{_IDENT}){{1,2}}", raw["table"]), _INVALID)
    if "metric" in raw:
        _require(type(raw["metric"]) is str and raw["metric"] in _METRICS, _INVALID)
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
    _require(type(keys) is list and len(keys) <= len(_DIMENSIONS)
             and all(key in _DIMENSIONS for key in keys) and len(keys) == len(set(keys)), _INVALID)
    return deepcopy(raw)


def _checked_sql(message, context, metric, groups):
    column, expression, _ = _METRICS[metric]
    selection = ", ".join([*groups, f"{expression} AS {column}"])
    expected = f"SELECT {selection} FROM {context['table']}"
    if "from" in context:
        expected += f" WHERE dt BETWEEN DATE '{context['from']}' AND DATE '{context['to']}'"
    if groups:
        expected += f" GROUP BY {', '.join(groups)} ORDER BY {column} DESC LIMIT 100"
    sql = message.get("generatedSql")
    _require(type(sql) is str and len(sql) <= 2048 and re.sub(r"[ \t\n\r]+", " ", sql) == expected, _INVALID)
    return sql


def _result(raw, groups, column):
    _require(type(raw) is dict, _INVALID)
    cols, rows = raw.get("columns"), raw.get("rows")
    _require(type(cols) is list and all(type(c) is dict for c in cols)
             and [c.get("name") for c in cols] == [*groups, column]
             and type(rows) is list and len(rows) <= (100 if groups else 1), _INVALID)
    values = []
    for row in rows:
        _require(type(row) is list and len(row) == len(cols), _INVALID)
        for value in row[:-1]:
            _require(value is None or (type(value) is str and len(value) <= 128 and value.isprintable())
                     or type(value) is int, _INVALID)
        value = row[-1]
        if type(value) is str and re.fullmatch(r"-?[0-9]{1,38}(?:\.[0-9]{1,38})?", value):
            value = float(value) if "." in value else int(value)
        if column == "pct":
            _require(value is None or type(value) is int or type(value) is float and math.isfinite(value), _INVALID)
        else:
            _require(type(value) is int and value >= 0, _INVALID)
        # The native client parses JSON numbers as JavaScript doubles.
        values.append([str(v) if type(v) is int and abs(v) >= 2**53 else v for v in [*row[:-1], value]])
    total = raw.get("rowCount", len(rows))
    duration = raw.get("durationMs", 0)
    _require(type(total) is int and len(rows) <= total <= (100 if groups else 1)
             and type(duration) is int and duration >= 0, _INVALID)
    columns = [dict(name=key, type="varchar") for key in groups]
    columns.append(dict(name=column, type="double" if column == "pct" else "bigint"))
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
             and (metric == "count" or "from" in context), _INVALID)
    column, _, formula = _METRICS[metric]
    _require(analysis.get("valueColumn", column) == column, _INVALID)
    details.update(valueColumn=column, formula=formula)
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
