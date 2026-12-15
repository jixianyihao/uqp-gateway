"""Reference Airflow 3 worker adapter for Workspace-approved node repairs."""
from __future__ import annotations

from datetime import date
from hashlib import sha256
import json
from urllib.parse import urlsplit

from uqp_quality import QualityRejected, _matches, _post, _require, _text


def connection_id(tenant: str, client: str) -> str:
    """Pin one worker-managed connection to the tenant and principal from the approved DAG."""
    key = json.dumps([tenant, client], ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return "uqp_repair_" + sha256(key).hexdigest()[:32]


def _decide(request):
    from airflow.sdk import Connection

    _require(type(request) is dict and set(request) == {
        "tenant", "jobId", "approvalId", "payloadSha256", "servicePrincipalClientId",
        "taskKey", "sourceRunId", "businessDate"
    })
    tenant, client = request["tenant"], request["servicePrincipalClientId"]
    _require(_text(tenant, 32) and _text(client, 128) and _text(request["jobId"], 40)
             and _text(request["approvalId"], 64) and _matches(request["payloadSha256"], r"[0-9a-f]{64}")
             and _matches(request["taskKey"], r"[A-Za-z][A-Za-z0-9_]{0,63}")
             and _matches(request["sourceRunId"], r"uqp_run-fix-[a-f0-9]{12}"))
    day = request["businessDate"]
    if day != "":
        _require(_matches(day, r"[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        try:
            _require(date.fromisoformat(day).year >= 1900)
        except ValueError:
            raise QualityRejected("Invalid repair date") from None

    conn = Connection.get(connection_id(tenant, client))
    _require(conn.login == client and conn.extra_dejson.get("tenant") == tenant
             and conn.schema == "https" and _matches(conn.host, r"[A-Za-z0-9.-]{1,253}")
             and (conn.port is None or type(conn.port) is int and 1 <= conn.port <= 65535)
             and _matches(conn.password, r"[A-Za-z0-9_-]{32,256}"))
    endpoint = urlsplit("https://" + conn.host + (f":{conn.port}" if conn.port else ""))
    response = _post(endpoint, conn.password, "decision", request)
    _require(set(response) == {"action", "taskKey", "sourceRunId"}
             and response["taskKey"] == request["taskKey"] and response["sourceRunId"] == request["sourceRunId"]
             and response["action"] in ("EXECUTE", "INHERIT", "EXCLUDE"))
    return response["action"]


def repair_decision(request: dict) -> str:
    """Fail closed. Never attach SQL, connection data or server responses to exception messages."""
    from airflow.exceptions import AirflowFailException

    try:
        return _decide(request)
    except QualityRejected:
        raise AirflowFailException("无法核验当前节点的修复授权") from None
    except Exception:
        raise RuntimeError("未收到节点修复确认，已停止触发执行器") from None
