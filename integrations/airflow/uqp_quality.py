"""Trusted Airflow 3 runner for a single published UQP quality node. Standard library only."""
from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from hashlib import sha256
from http.client import HTTPException, HTTPSConnection
import json
import os
import re
import ssl
from time import sleep
from urllib.parse import urlsplit


class QualityRejected(RuntimeError):
    """Permanent rejection. Never include SQL, upstream error text or credentials."""


class QualityUnavailable(RuntimeError):
    """Transient failure. The next Airflow attempt must have its own try_number."""


def _require(condition):
    if not condition:
        raise QualityRejected("无法核实已发布质量节点、执行配置或服务回执")


def _matches(value, pattern):
    return type(value) is str and re.fullmatch(pattern, value)


def _text(value, size, empty=False):
    return (type(value) is str and (empty or value) and len(value) <= size
            and value.strip() == value and value.isprintable())


def _digest(value):
    return sha256(value.encode("utf-8")).hexdigest()


def _run_id(tenant, job, source):
    if _matches(source, r"uqp_run-(?:fix-)?[a-f0-9]{12}"):
        return source.removeprefix("uqp_")
    _require(_matches(source, r"(?:scheduled|asset_triggered)__[A-Za-z0-9_.~:+-]{1,239}"))
    key = json.dumps([tenant, job, source], ensure_ascii=False, separators=(",", ":"))
    return "run-" + _digest(key)[:36]


def _post(endpoint, token, operation, payload):
    # HTTPSConnection makes no redirect or proxy requests. A retry reuses the exact serialized bytes.
    path = "/ws/api/v1/internal/etl/" + {
        "resolve": "quality/resolve", "observations": "quality/observations", "decision": "repair/decision",
        "scheduled": "scheduled/runs",
    }[operation]
    data = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json", "Accept": "application/json"}
    ca_file = os.environ.get("UQP_CA_CERT_FILE", "").strip()
    tls = ssl.create_default_context(cafile=ca_file) if ca_file else ssl.create_default_context()
    for delay in (0, 0.25, 1):
        if delay:
            sleep(delay)
        conn = HTTPSConnection(endpoint.hostname, endpoint.port, timeout=10, context=tls)
        try:
            conn.set_debuglevel(0)
            conn.request("POST", path, data, headers)
            response = conn.getresponse()
            status = response.status
            raw = response.read(1_048_577)
        except ssl.SSLCertVerificationError:
            raise QualityRejected("无法验证 Workspace HTTPS 证书") from None
        except (OSError, HTTPException):
            continue
        finally:
            conn.close()
        if status in (408, 429) or status >= 500:
            continue
        _require(len(raw) <= 1_048_576)
        try:
            result = json.loads(raw)
        except (ValueError, RecursionError):
            if status in (200, 201):
                continue
            raise QualityRejected("质量服务拒绝请求") from None
        _require(type(result) is dict)
        if status == 409 and result.get("code") in ("QUALITY_RUN_NOT_READY", "REPAIR_RUN_NOT_READY"):
            continue
        if status == 409 and result.get("code") == "QUALITY_RECEIPT_CONFLICT":
            raise QualityRejected("同一尝试已有不同的质量回执，已停止执行")
        _require(status == 200 or (status == 201 and operation != "scheduled"))
        return result
    raise QualityUnavailable("未获得质量服务确认，请核对本次运行")


# The server recompiles the approved rule. This shape check catches a wrong endpoint or
# accidental detail query before passing the server's SQL to the trusted execution adapter.
_IDENT = r"[a-zA-Z_][a-zA-Z0-9_]{0,127}"
_SOURCE = r"[a-zA-Z_][a-zA-Z0-9_$-]{0,127}"
_VALUE = rf"(?:{_IDENT}|-?[0-9]+(?:\.[0-9]+)?|CAST\('-?[0-9]+' AS DECIMAL\(38, 0\)\))"
_CHECK = re.compile(
    rf"SELECT COUNT\(\*\) AS checked_rows, COUNT\(CASE WHEN \({_IDENT} "
    rf"(?:IS NOT NULL|(?:<=|<|=|!=|>|>=) {_VALUE})\) THEN NULL ELSE 1 END\) AS failed_rows\n"
    rf"FROM ({_SOURCE}(?:\.{_SOURCE}){{0,2}})\Z"
)


def _count_sql(sql, catalog, schema):
    _require(type(sql) is str)
    match = _CHECK.search(sql)
    _require(match)
    source = match.group(1)
    if match.start():
        # The compiler emits a linear CTE chain. Quoted filter values are data, not SQL delimiters.
        prefix = re.sub(r"'[^']*'", "''", sql[:match.start()])
        _require(prefix.startswith("WITH ") and prefix.endswith("\n)\n")
                 and not re.search(r";|--|/\*|\b(?:UNION|INTERSECT|EXCEPT|JOIN)\b", prefix, re.I))
        steps = prefix[5:-3].split("\n),\n")
        _require(source == f"step_{len(steps)}")
        for index, step in enumerate(steps, 1):
            parts = step.split("\n  FROM ")
            _require(len(parts) == 2 and parts[0].startswith(f"step_{index} AS (\n  SELECT "))
            table = parts[1].split("\n", 1)[0]
            if index == 1:
                source = table
            else:
                _require(table == f"step_{index - 1}")
    parts = source.split(".")
    expected = [catalog, schema] if catalog and schema else [schema] if schema else []
    _require(parts[:-1] == expected and "--" not in source and all(_matches(p, _SOURCE) for p in parts))
    return sql


def _count(value):
    if _matches(value, r"0|[1-9][0-9]{0,18}"):
        value = int(value)
    _require(type(value) is int and 0 <= value <= 2**63 - 1)
    return value


def _counts(result):
    _require(isinstance(result, Mapping) and result.get("status") == "SUCCEEDED" and result.get("truncated") is False
             and type(result.get("rowCount")) is int and result["rowCount"] == 1)
    columns, rows = result.get("columns"), result.get("rows")
    _require(type(columns) is list and len(columns) == 2
             and all(isinstance(c, Mapping) for c in columns)
             and [c.get("name") for c in columns] == ["checked_rows", "failed_rows"]
             and type(rows) is list and len(rows) == 1 and type(rows[0]) is list and len(rows[0]) == 2)
    checked, failed = map(_count, rows[0])
    _require(failed <= checked)
    return checked, failed


@dataclass(frozen=True)
class QualityRunner:
    """Construct inside the worker from a fixed binding, never from dag_run.conf or templated parameters."""

    workspace_url: str
    tenant: str
    service_principal_client_id: str
    runner_dag_id: str
    read_secret: Callable[[], str] = field(repr=False)
    execute_sql: Callable[..., Mapping] = field(repr=False)

    def __call__(self):
        from airflow.exceptions import AirflowFailException
        from airflow.sdk import get_current_context

        try:
            return self.run(get_current_context())
        except QualityRejected as failure:
            raise AirflowFailException(str(failure)) from None

    def run(self, context):
        try:
            return self._run(context)
        except (QualityRejected, QualityUnavailable):
            raise
        except Exception:
            raise QualityUnavailable("质量检查未完成，请核对运行配置") from None

    def _run(self, context):
        endpoint = urlsplit(self.workspace_url)
        _require(endpoint.scheme == "https" and endpoint.hostname and not endpoint.username and "@" not in endpoint.netloc
                 and endpoint.path in ("", "/") and not endpoint.query and not endpoint.fragment
                 and _text(self.tenant, 32) and _text(self.service_principal_client_id, 128)
                 and _matches(self.runner_dag_id, r"[A-Za-z0-9_.-]{1,250}"))
        run, attempt = context["dag_run"], context["ti"].try_number
        conf = run.conf
        _require(isinstance(conf, Mapping) and run.dag_id == self.runner_dag_id == conf.get("runnerDagId")
                 and self.tenant == conf.get("tenant") and self.service_principal_client_id == conf.get("servicePrincipalClientId")
                 and type(attempt) is int and type(conf.get("maxRetries")) is int and 1 <= attempt <= conf["maxRetries"] + 1 <= 6)
        tasks = conf.get("tasks")
        _require(type(tasks) is list and len(tasks) == 1 and isinstance(tasks[0], Mapping))
        node = tasks[0]
        key, quality = node.get("taskKey"), node.get("quality")
        _require(node.get("readOnly") is True and "qualitySource" not in node and "businessDateOffsetDays" not in node
                 and node.get("queryId", "") == ""
                 and type(quality) is dict and set(quality) == {"ruleKey", "ruleSha256", "policy"}
                 and _matches(quality["ruleKey"], r"[A-Za-z][A-Za-z0-9_]{0,39}")
                 and key == "quality_" + quality["ruleKey"]
                 and _matches(quality["ruleSha256"], r"[a-f0-9]{64}") and quality["policy"] in ("KEEP", "DROP", "FAIL"))
        job, source = conf.get("jobId"), conf.get("sourceRunId")
        _require(_text(job, 40) and _text(conf.get("approvalId"), 64) and _matches(conf.get("payloadSha256"), r"[0-9a-f]{64}"))
        dag_id = "uqp_" + _digest(self.tenant + "/" + job)[:32]
        expected_run = _run_id(self.tenant, job, source)
        if expected_run.startswith("run-fix-"):
            _require(conf.get("repairProtocol") == "uqp-repair-v1")
        runner_id = "uqp_" + _digest(dag_id + ":" + source + ":node_" + key)
        _require(conf.get("dagId") == dag_id and run.run_id == runner_id == conf.get("runId"))
        binding = dict(tenant=self.tenant, jobId=job, approvalId=conf["approvalId"], payloadSha256=conf["payloadSha256"],
                       servicePrincipalClientId=self.service_principal_client_id, taskKey=key)
        try:
            token = self.read_secret()
        except Exception:
            raise QualityUnavailable("未能读取质量服务凭据") from None
        _require(_matches(token, r"[A-Za-z0-9_-]{32,256}"))
        resolved = _post(endpoint, token, "resolve", dict(binding, sourceRunId=source, runnerRunId=run.run_id))
        _require(resolved.get("runId") == expected_run and all(resolved.get(k) == v for k, v in quality.items()))
        observation = dict(binding, **quality, runId=resolved["runId"], attempt=attempt)
        try:
            _require(resolved.get("engine") in ("SPARK", "TRINO") and _text(resolved.get("cid"), 128)
                     and all(_text(resolved.get(k), 128, empty=True) for k in ("catalog", "schema")))
            sql = _count_sql(resolved.get("countSql"), resolved["catalog"], resolved["schema"])
            result = self.execute_sql(engine=resolved["engine"], sql=sql,
                                      cid=resolved["cid"], catalog=resolved["catalog"], schema=resolved["schema"])
            checked, failed = _counts(result)
        except Exception:
            outcome = "UNAVAILABLE"
        else:
            observation.update(inputCount=str(checked), invalidCount=str(failed))
            outcome = "PASSED" if not failed else "BLOCKED" if quality["policy"] == "FAIL" else "VIOLATIONS"
        receipt = _post(endpoint, token, "observations", dict(observation, outcome=outcome))
        _require(type(receipt.get("created")) is bool)
        if outcome == "BLOCKED":
            raise QualityRejected("质量规则未通过，已阻断后续任务")
        if outcome == "UNAVAILABLE":
            raise QualityUnavailable("未取得完整的质量统计，已阻断后续任务")
        return outcome
