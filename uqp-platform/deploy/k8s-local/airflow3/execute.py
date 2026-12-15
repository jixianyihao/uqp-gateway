"""Execute one rendered task from a trusted Workspace release on the local Trino gateway."""
import base64
import http.client
import json
import os
import re
import ssl
import time
from pathlib import Path
from urllib.parse import urlsplit


_RUNNER = Path("/etc/uqp/runner")
_BINDING = {
    "tenant": "tenant",
    "servicePrincipalId": "principal-id",
    "servicePrincipalClientId": "client-id",
}
_TARGET = {"cid": "X-Uqp-Data-Source", "catalog": "X-Trino-Catalog", "schema": "X-Trino-Schema"}


class _Rejected(RuntimeError):
    """Only fixed diagnostic messages may cross the Airflow task boundary."""


def _require(condition, message):
    if not condition:
        raise _Rejected(message)


def _text(value):
    return isinstance(value, str) and value and value == value.strip() and value.isprintable()


def _validate(task, release):
    # The caller loads and verifies the approval snapshot and renders business dates.
    # Never substitute a task or credentials from the trigger's dag_run.conf.
    _require(isinstance(task, dict) and isinstance(release, dict)
             and _text(release.get("approvalId"))
             and re.fullmatch(r"[0-9a-f]{64}", release.get("payloadSha256", ""))
             and isinstance(release.get("tasks"), list) and task in release["tasks"],
             "Missing approved UQP task")
    _require(task.get("engine") == "TRINO" and type(task.get("readOnly")) is bool
             and _text(task.get("name")) and isinstance(task.get("sql"), str) and task["sql"].strip(),
             "Invalid UQP Trino task")
    for key in _TARGET:
        value = task.get(key)
        _require(value == "" or (_text(value) and value.isascii()), "Invalid UQP Trino target")
    for obj in (task, release):
        _require(not any(k.lower() in {"token", "bearertoken", "sessioncookie", "cookie", "authorization",
                                       "ssotoken", "accesstoken"} for k in obj),
                 "UQP runner rejects supplied credentials")


def _identity(release):
    # Pin one atomic Kubernetes Secret projection across all four reads, including rotations.
    snapshot = _RUNNER / "..data"
    root = snapshot.resolve(strict=True) if snapshot.is_symlink() else _RUNNER
    for key, filename in _BINDING.items():
        value = (root / filename).read_text(encoding="utf-8").removesuffix("\n")
        _require(_text(value) and value == release.get(key), "UQP release identity mismatch")
    token = (root / "token").read_text(encoding="ascii").removesuffix("\n")
    # Reject personal SSO tokens locally. Only the gateway authenticates the signature,
    # expiry, revocation and current service-account grants.
    _require(re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token),
             "UQP runner requires a Console service token")
    payload = token.split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    audience = claims.get("aud")
    _require(claims.get("iss") == "uqp-console" and claims.get("workload") == "ETL"
             and (audience == "uqp-gateway" or isinstance(audience, list) and "uqp-gateway" in audience)
             and claims.get("sub") == release["servicePrincipalClientId"],
             "UQP runner requires the bound ETL service identity")
    return token


def _origin(url):
    _require(_text(url) and url.isascii() and "\\" not in url and "#" not in url, "Invalid UQP URL")
    parts = urlsplit(url)
    _require(parts.scheme == "https" and parts.hostname and parts.username is None
             and parts.port != 0, "Invalid UQP HTTPS origin")
    return (parts.hostname, parts.port or 443), parts


def _page(origin, context, path, token, task=None, *, deadline=None):
    # http.client never follows redirects or looks up proxy credentials. Even on
    # subsequent pages, only the validated gateway origin opens a connection.
    headers = {"Authorization": "Bearer " + token}
    body = None
    if task is not None:
        headers.update({
            "Content-Type": "text/plain; charset=utf-8",
            "X-Trino-Client-Tags": "uqp.wl=ETL",
            "X-Uqp-Read-Only": "true" if task["readOnly"] else "false",
        })
        headers.update({header: task[key] for key, header in _TARGET.items() if task[key]})
        body = task["sql"].encode("utf-8")
    timeout = 30 if deadline is None else min(30, deadline - time.monotonic())
    _require(timeout > 0, "Approved manual job timeout exceeded")
    connection = http.client.HTTPSConnection(*origin, timeout=timeout, context=context)
    try:
        connection.request("POST" if body is not None else "GET", path, body=body, headers=headers)
        with connection.getresponse() as response:
            _require(response.status == 200, "UQP gateway request failed")
            page = json.load(response)
    finally:
        connection.close()
    _require(isinstance(page, dict) and page.get("error") is None, "UQP Trino execution failed")
    return page


def _execute(task, release, deadline):
    _validate(task, release)
    token = _identity(release)
    origin, base = _origin(os.environ["UQP_GATEWAY_ANALYTIC_URL"])
    _require(base.path in ("", "/") and not base.query, "Invalid UQP gateway address")
    context = ssl.create_default_context(cafile=os.environ["UQP_CA_CERT_FILE"])
    page = _page(origin, context, "/v1/statement", token, task, deadline=deadline)
    query_id = page.get("id")
    _require(isinstance(query_id, str) and re.fullmatch(r"[a-zA-Z0-9_-]+", query_id),
             "Missing Trino query ID")
    rows = 0
    previous = None
    while True:
        _require(page.get("id") == query_id, "Trino query ID changed")
        data = page.get("data")
        if data is not None:
            _require(isinstance(data, list), "Invalid Trino data page")
            rows += len(data)
        url = page.get("nextUri")
        if url is None:
            return {"task": task["name"], "engine": "TRINO", "rows": rows,
                    "queryId": query_id, "status": "SUCCEEDED"}
        page_origin, target = _origin(url)
        _require(page_origin == origin and target.path.startswith("/v1/statement/")
                 and ".." not in target.path and url != previous, "Invalid Trino pagination URL")
        previous = url
        path = target.path + ("?" + target.query if target.query else "")
        page = _page(origin, context, path, token, deadline=deadline)


def execute(task: dict, release: dict, *, deadline=None) -> dict:
    """Return counts and query identity only. Keep raw exceptions out of Airflow logs."""
    try:
        return _execute(task, release, deadline)
    except _Rejected as exc:
        message = str(exc)
    except Exception:
        message = "UQP Trino runner configuration, transport or response error"
    raise RuntimeError(message)
