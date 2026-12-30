"""Zero-sidecar Apache Airflow 3.4.1 Dynamic DAG Factory for self-hosted UQP Workspace.

Drop this single file into your Airflow 3 ``dags/`` folder (no sidecar container, no generated
``uqp_*.py`` files on disk). On every DAG parse cycle it fetches approved Workspace releases via
an ETag-cached snapshot and registers one native Airflow 3 DAG per approved job supporting:
  - Manual runs (``uqp_run-*`` / ``manual__``) with runtime businessDate & parameter overrides
  - Scheduled runs (``scheduled__``) via ``CronTriggerTimetable``
  - Data-aware Asset triggers (``asset_triggered__``) via Airflow 3 ``Asset`` / ``AssetOrTimeSchedule``
  - Native Airflow 3 Backfills (``backfill__``) via ``POST /api/v2/backfills``
  - Downstream Asset emission (``emit_uqp_assets``) on BOTH manual and scheduled completions.

Environment variables:
  UQP_WORKSPACE_URL          Base URL of uqp-workspace (https://... or http://... in cluster)
  UQP_RUNNER_TOKEN_FILE      Path to scoped runner bearer token (default /etc/uqp/hosted/token)
  UQP_RUNNER_SCOPE_DIR       Dir containing tenant, principal-id, client-id, token (default /etc/uqp/runner)
  UQP_GATEWAY_ANALYTIC_URL   HTTPS URL of uqp-gateway analytic endpoint
  UQP_CA_CERT_FILE           Optional PEM CA bundle for internal TLS verification
  UQP_FACTORY_CACHE_FILE     Local atomic snapshot cache (default /tmp/uqp_releases_cache.json)
  UQP_FACTORY_REFRESH_SEC    Minimum seconds between ETag refresh probes (default 30)
  UQP_FACTORY_MAX_STALE_SEC  Max seconds to keep serving cached DAGs if Workspace is unreachable (default 600)
"""
from __future__ import annotations

import base64
from datetime import date, timedelta
from functools import reduce
from graphlib import TopologicalSorter
import hashlib
import http.client
import json
import logging
import operator as _op
import os
from pathlib import Path
import re
import ssl
import tempfile
import time
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo

log = logging.getLogger(__name__)

RELEASES_PATH = "/ws/api/v1/internal/etl/hosted/releases"
DEFAULT_TOKEN_FILE = "/etc/uqp/hosted/token"
DEFAULT_RUNNER_DIR = "/etc/uqp/runner"
DEFAULT_CACHE_FILE = "/tmp/uqp_releases_cache.json"
DEFAULT_REFRESH_SEC = 30
DEFAULT_MAX_STALE_SEC = 600
MAX_RELEASES_BYTES = 16 * 1024 * 1024
MAX_TRINO_PAGE_BYTES = 16 * 1024 * 1024
QUERY_ID_RE = re.compile(r"[a-zA-Z0-9_-]{1,128}")

BINDING_FIELDS = ("tenant", "jobId", "approvalId", "payloadSha256")
TASK_KEY_RE = re.compile(r"[a-zA-Z][a-zA-Z0-9_]{0,63}")
PARAM_KEY_RE = re.compile(r"[a-zA-Z][a-zA-Z0-9_]{0,63}")
TABLE_FQN_RE = re.compile(r"[a-z0-9_]{1,64}(?:\.[a-z0-9_]{1,64}){1,2}")
PARAM_VAR_RE = re.compile(r"\$\{([a-zA-Z][a-zA-Z0-9_]{0,63})\}")
PARAM_NUM_RE = re.compile(r"^[+-]?[0-9]+(?:\.[0-9]+)?$")
DATE_RE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
FORBIDDEN_PARAM_KEYS = frozenset({
    "business_date", "token", "bearertoken", "sessioncookie", "cookie",
    "authorization", "ssotoken", "accesstoken", "password", "secret", "apikey",
})
TARGET_HEADERS = {"cid": "X-Uqp-Data-Source", "catalog": "X-Trino-Catalog", "schema": "X-Trino-Schema"}


def dag_id_for(release: dict) -> str:
    key = "/".join(str(release[f]) for f in BINDING_FIELDS)
    return "uqp_" + hashlib.sha256(key.encode("utf-8")).hexdigest()[:32]


def _ssl_context() -> ssl.SSLContext | None:
    ca = os.environ.get("UQP_CA_CERT_FILE", "").strip()
    return ssl.create_default_context(cafile=ca) if ca else ssl.create_default_context()


def _parse_origin(url: str, *, require_https: bool = False) -> tuple[tuple[str, int], object]:
    raw = (url or "").strip()
    if not raw or not raw.isascii() or "\\" in raw or "#" in raw:
        raise ValueError("Invalid UQP service URL")
    parts = urlsplit(raw)
    allowed_schemes = ("https",) if require_https else ("http", "https")
    if (parts.scheme not in allowed_schemes
            or not parts.hostname
            or parts.username is not None
            or parts.password is not None
            or parts.port == 0):
        raise ValueError("Invalid UQP service URL" + (" (HTTPS required)" if require_https else ""))
    default_port = 443 if parts.scheme == "https" else 80
    return (parts.hostname, parts.port or default_port), parts


def _http_connection(base_url: str, timeout: int = 8, *, require_https: bool = False) -> tuple[http.client.HTTPConnection, str]:
    (host, port), parts = _parse_origin(base_url, require_https=require_https)
    if parts.scheme == "https":
        conn = http.client.HTTPSConnection(host, port, timeout=timeout, context=_ssl_context())
    else:
        conn = http.client.HTTPConnection(host, port, timeout=timeout)
    return conn, parts.path.rstrip("/")


def _read_scope(runner_dir: Path | None = None) -> dict[str, str]:
    root = runner_dir or Path(os.environ.get("UQP_RUNNER_SCOPE_DIR", DEFAULT_RUNNER_DIR))
    snap = root / "..data"
    resolved = snap.resolve(strict=True) if snap.is_symlink() else root
    return {
        "tenant": (resolved / "tenant").read_text(encoding="utf-8").strip(),
        "servicePrincipalId": (resolved / "principal-id").read_text(encoding="utf-8").strip(),
        "servicePrincipalClientId": (resolved / "client-id").read_text(encoding="utf-8").strip(),
    }


def _read_runner_token() -> str:
    token_path = Path(os.environ.get("UQP_RUNNER_TOKEN_FILE", DEFAULT_TOKEN_FILE))
    token = token_path.read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[a-zA-Z0-9_-]{32,256}", token):
        raise ValueError("Invalid UQP runner bearer token format")
    return token


def _read_service_jwt(release: dict, runner_dir: Path | None = None) -> str:
    root = runner_dir or Path(os.environ.get("UQP_RUNNER_SCOPE_DIR", DEFAULT_RUNNER_DIR))
    snap = root / "..data"
    resolved = snap.resolve(strict=True) if snap.is_symlink() else root
    for key, fname in (("tenant", "tenant"), ("servicePrincipalId", "principal-id"), ("servicePrincipalClientId", "client-id")):
        val = (resolved / fname).read_text(encoding="utf-8").strip()
        if not val or val != release.get(key):
            raise RuntimeError("UQP release identity mismatch")
    jwt_token = (resolved / "token").read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", jwt_token):
        raise RuntimeError("UQP runner requires a valid Console ETL service JWT")
    payload = jwt_token.split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    aud = claims.get("aud")
    if (claims.get("iss") != "uqp-console" or claims.get("workload") != "ETL"
            or not (aud == "uqp-gateway" or (isinstance(aud, list) and "uqp-gateway" in aud))
            or claims.get("sub") != release.get("servicePrincipalClientId")):
        raise RuntimeError("UQP runner rejects non-ETL or mismatched JWT")
    return jwt_token


def _atomic_write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".uqp-cache-", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, ensure_ascii=False)
        os.replace(tmp, path)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def load_releases_cached(
    *,
    workspace_url: str | None = None,
    scope: dict[str, str] | None = None,
    token: str | None = None,
    cache_file: Path | None = None,
    refresh_sec: int | None = None,
    max_stale_sec: int | None = None,
    now_fn=time.time,
    fetcher=None,
) -> list[dict]:
    """Fetch approved Workspace releases with local ETag 304 caching and stale-while-error fallback."""
    cache_path = cache_file or Path(os.environ.get("UQP_FACTORY_CACHE_FILE", DEFAULT_CACHE_FILE))
    refresh = DEFAULT_REFRESH_SEC if refresh_sec is None else max(1, int(refresh_sec))
    max_stale = DEFAULT_MAX_STALE_SEC if max_stale_sec is None else max(refresh, int(max_stale_sec))
    now = float(now_fn())

    ws_url = (workspace_url if workspace_url is not None else os.environ.get("UQP_WORKSPACE_URL", "")).strip()
    effective_scope = scope
    if effective_scope is None and ws_url:
        try:
            effective_scope = _read_scope()
        except Exception:
            effective_scope = None

    def _cache_matches_scope(entry: dict | None) -> bool:
        if not isinstance(entry, dict) or not isinstance(entry.get("releases"), list):
            return False
        if ws_url and entry.get("workspaceUrl") and entry.get("workspaceUrl") != ws_url:
            return False
        if effective_scope is not None:
            if entry.get("tenant") != effective_scope.get("tenant"):
                return False
            if entry.get("servicePrincipalClientId") != effective_scope.get("servicePrincipalClientId"):
                return False
        return True

    cached = None
    if cache_path.is_file():
        try:
            raw_cached = json.loads(cache_path.read_text(encoding="utf-8"))
            if _cache_matches_scope(raw_cached):
                cached = raw_cached
        except Exception:
            cached = None

    if cached is not None:
        age = now - float(cached.get("fetchedAt", 0))
        if 0 <= age < refresh:
            return cached["releases"]

    if not ws_url:
        return cached["releases"] if cached is not None else []

    etag = cached.get("etag", "") if isinstance(cached, dict) else ""
    try:
        if effective_scope is None:
            effective_scope = _read_scope()
        effective_token = token if token is not None else _read_runner_token()
        if fetcher is not None:
            status, new_etag, body = fetcher(ws_url, effective_scope, effective_token, etag)
        else:
            status, new_etag, body = _fetch_remote_releases(ws_url, effective_scope, effective_token, etag)
        if status == 304 and cached is not None:
            cached["fetchedAt"] = now
            _atomic_write_json(cache_path, cached)
            return cached["releases"]
        if status == 200 and isinstance(body, dict) and isinstance(body.get("releases"), list):
            validated = [r for r in body["releases"] if _is_valid_release(r, effective_scope)]
            entry = {
                "fetchedAt": now,
                "etag": new_etag or "",
                "workspaceUrl": ws_url,
                "tenant": effective_scope.get("tenant", ""),
                "servicePrincipalClientId": effective_scope.get("servicePrincipalClientId", ""),
                "releases": validated,
            }
            _atomic_write_json(cache_path, entry)
            return validated
        raise RuntimeError(f"Unexpected Workspace releases response HTTP {status}")
    except Exception as exc:
        if cached is not None:
            age = now - float(cached.get("fetchedAt", 0))
            if 0 <= age <= max_stale:
                log.warning("Workspace releases refresh failed (%s); using cached snapshot (age=%.1fs)", exc, age)
                return cached["releases"]
        log.error("Workspace releases unavailable and cache expired/missing: %s", exc)
        return []


def _fetch_remote_releases(ws_url: str, scope: dict[str, str], token: str, etag: str) -> tuple[int, str, dict | None]:
    conn, base_path = _http_connection(ws_url, timeout=8)
    try:
        headers = {
            "Authorization": "Bearer " + token,
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        if etag:
            headers["If-None-Match"] = etag
        payload = json.dumps({
            "tenant": scope["tenant"],
            "servicePrincipalClientId": scope["servicePrincipalClientId"],
        }).encode("utf-8")
        conn.request("POST", base_path + RELEASES_PATH, body=payload, headers=headers)
        resp = conn.getresponse()
        raw = resp.read(MAX_RELEASES_BYTES + 1)
        if len(raw) > MAX_RELEASES_BYTES:
            raise ValueError("Workspace releases payload exceeded size limit")
        resp_etag = resp.getheader("ETag") or ""
        if resp.status == 304:
            return 304, resp_etag or etag, None
        if resp.status != 200:
            return resp.status, "", None
        return 200, resp_etag, json.loads(raw.decode("utf-8"))
    finally:
        conn.close()


def _is_valid_release(release: dict, scope: dict[str, str]) -> bool:
    try:
        validate_release(release, scope)
        return True
    except ValueError as exc:
        log.warning("Skipping invalid UQP release %s: %s", release.get("jobId"), exc)
        return False


def validate_release(release: dict, scope: dict[str, str] | None = None) -> None:
    if not isinstance(release, dict):
        raise ValueError("release must be object")
    if scope is not None:
        for k in ("tenant", "servicePrincipalClientId"):
            if scope.get(k) and release.get(k) != scope[k]:
                raise ValueError(f"release {k} mismatch")
    if (not re.fullmatch(r"[a-zA-Z0-9_-]{1,40}", str(release.get("jobId", "")))
            or not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", str(release.get("approvalId", "")))
            or not re.fullmatch(r"[a-f0-9]{64}", str(release.get("payloadSha256", "")))
            or type(release.get("enabled")) is not bool
            or not isinstance(release.get("scheduleCron"), str)
            or not isinstance(release.get("timezone"), str) or not release["timezone"].strip()
            or type(release.get("maxRetries")) is not int or not 0 <= release["maxRetries"] <= 5
            or type(release.get("timeoutSec")) is not int or not 10 <= release["timeoutSec"] <= 3600):
        raise ValueError("invalid release metadata")
    max_conc = release.get("maxConcurrentRuns", 1)
    if type(max_conc) is not int or not 1 <= max_conc <= 20:
        raise ValueError("invalid maxConcurrentRuns")
    tasks = release.get("tasks")
    if not isinstance(tasks, list) or not tasks or not all(isinstance(t, dict) for t in tasks):
        raise ValueError("invalid tasks")
    for task in tasks:
        if task.get("engine") != "TRINO":
            raise ValueError(f"unsupported task engine for DAG factory: {task.get('engine')}")
        if "quality" in task:
            raise ValueError("quality callback tasks are not supported by direct DAG factory")
        if not isinstance(task.get("sql"), str) or not task["sql"].strip():
            raise ValueError("task missing sql")
    _resolve_parents(tasks)
    _validate_parameters(release.get("parameters"))
    _extract_assets(release.get("triggerConfig"), release["tenant"])


def _resolve_parents(tasks: list[dict]) -> list[list[int]]:
    if not any("taskKey" in t or "dependsOn" in t for t in tasks):
        return [[i - 1] if i else [] for i in range(len(tasks))]
    indexes: dict[str, int] = {}
    graph: dict[str, list[str]] = {}
    for i, task in enumerate(tasks):
        key = task.get("taskKey", "")
        deps = task.get("dependsOn", [])
        if (not isinstance(key, str) or not TASK_KEY_RE.fullmatch(key) or key in indexes
                or not isinstance(deps, list) or not all(isinstance(d, str) and TASK_KEY_RE.fullmatch(d) for d in deps)
                or len(set(deps)) != len(deps)):
            raise ValueError("invalid task dependency graph")
        indexes[key] = i
        graph[key] = deps
    if any(dep not in indexes for deps in graph.values() for dep in deps):
        raise ValueError("unknown parent taskKey")
    TopologicalSorter(graph).prepare()
    return [[indexes[dep] for dep in task.get("dependsOn", [])] for task in tasks]


def _validate_parameters(params: dict | None) -> None:
    if params is None:
        return
    if not isinstance(params, dict) or len(params) > 32:
        raise ValueError("invalid parameters")
    for k, v in params.items():
        if (not isinstance(k, str) or not PARAM_KEY_RE.fullmatch(k) or k.lower() in FORBIDDEN_PARAM_KEYS
                or not isinstance(v, str) or len(v) > 256
                or any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in v)
                or any(tok in v for tok in ("{{", "{%", "{#", "${"))):
            raise ValueError(f"invalid parameter entry: {k}")


def _extract_assets(trigger_config: dict | None, tenant: str) -> dict:
    if not trigger_config:
        return {}
    if not isinstance(trigger_config, dict):
        raise ValueError("invalid triggerConfig")
    inputs = trigger_config.get("assetInputs") or []
    outputs = trigger_config.get("assetOutputs") or []
    logic = trigger_config.get("assetLogic", "ALL")
    if (not isinstance(inputs, list) or not isinstance(outputs, list)
            or len(inputs) > 16 or len(outputs) > 16 or logic not in ("ALL", "ANY")):
        raise ValueError("invalid triggerConfig assets")
    in_uris = []
    for fqn in inputs:
        if not isinstance(fqn, str) or not TABLE_FQN_RE.fullmatch(fqn):
            raise ValueError("invalid asset input table")
        in_uris.append(f"uqp://{tenant}/table/{fqn}")
    out_uris = []
    for fqn in outputs:
        if not isinstance(fqn, str) or not TABLE_FQN_RE.fullmatch(fqn):
            raise ValueError("invalid asset output table")
        out_uris.append(f"uqp://{tenant}/table/{fqn}")
    if set(inputs) & set(outputs):
        raise ValueError("self-referencing asset trigger")
    res = {}
    if in_uris:
        res["assetInputUris"] = in_uris
        res["assetLogic"] = logic
    if out_uris:
        res["assetOutputUris"] = out_uris
    return res


def bind_sql_parameters(sql: str, params: dict[str, str]) -> str:
    """Lexical SQL parameter binding: quoted literal escaping and strict numeric bare substitution."""
    if "${" not in sql or not params:
        return sql
    out, i, n = [], 0, len(sql)
    while i < n:
        c = sql[i]
        if c == "-" and i + 1 < n and sql[i + 1] == "-":
            end = i + 2
            while end < n and sql[end] not in ("\n", "\r"):
                end += 1
            out.append(sql[i:end])
            i = end
        elif c == "/" and i + 1 < n and sql[i + 1] == "*":
            end = sql.find("*/", i + 2)
            end = n if end < 0 else end + 2
            out.append(sql[i:end])
            i = end
        elif c in ('"', "`"):
            end = i + 1
            while end < n:
                if sql[end] == c:
                    if end + 1 < n and sql[end + 1] == c:
                        end += 2
                        continue
                    end += 1
                    break
                end += 1
            ident = sql[i:end]
            if any(m.group(1) in params for m in PARAM_VAR_RE.finditer(ident)):
                raise ValueError("Parameter placeholder forbidden inside SQL identifier")
            out.append(ident)
            i = end
        elif c == "'":
            end = i + 1
            closed = False
            while end < n:
                if sql[end] == "'":
                    if end + 1 < n and sql[end + 1] == "'":
                        end += 2
                        continue
                    closed = True
                    end += 1
                    break
                end += 1
            lit = sql[i:end]
            if closed:
                inner = lit[1:-1]
                full = PARAM_VAR_RE.fullmatch(inner)
                if full and full.group(1) in params:
                    out.append("'" + params[full.group(1)].replace("'", "''") + "'")
                    i = end
                    continue
                if any(m.group(1) in params for m in PARAM_VAR_RE.finditer(inner)):
                    raise ValueError("String parameter must occupy an entire single-quoted literal")
            out.append(lit)
            i = end
        elif c == "$" and i + 1 < n and sql[i + 1] == "{":
            m = PARAM_VAR_RE.match(sql, i)
            if m and m.group(1) in params:
                val = params[m.group(1)]
                if not PARAM_NUM_RE.fullmatch(val):
                    raise ValueError("Unquoted parameter must be strictly numeric")
                out.append(" " + val + " ")
                i = m.end()
                continue
            out.append(c)
            i += 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def render_task_sql(release: dict, index: int, *, run_type: str, when, conf: dict | None = None) -> str:
    """Resolve ${business_date} and declared ${param} values safely for all 4 run types."""
    conf = conf or {}
    task = release["tasks"][index]
    sql = task["sql"]
    offset = task.get("businessDateOffsetDays")
    # Never let a single conf.businessDate pin all runs in a multi-day Airflow backfill.
    requested_date = None if run_type == "BACKFILL" else conf.get("businessDate")
    if offset is not None or requested_date is not None:
        if offset is None:
            raise ValueError("businessDate provided for non-dated job")
        if type(offset) is not int or not -31 <= offset <= 0:
            raise ValueError("invalid businessDateOffsetDays")
        if requested_date is not None:
            if not isinstance(requested_date, str) or not DATE_RE.fullmatch(requested_date):
                raise ValueError("invalid businessDate format")
            day = date.fromisoformat(requested_date)
        else:
            if when is None:
                raise ValueError(f"missing trigger timestamp for run_type={run_type}")
            day = when.astimezone(ZoneInfo(release["timezone"])).date() + timedelta(days=offset)
        sql = sql.replace("${business_date}", day.isoformat())

    declared = release.get("parameters") or {}
    overrides = conf.get("parameters")
    if overrides and not declared:
        raise ValueError("parameters not enabled for this release")
    params = dict(declared)
    if overrides is not None:
        if not isinstance(overrides, dict):
            raise ValueError("invalid parameter overrides")
        for k, v in overrides.items():
            if k not in declared or not isinstance(v, str) or len(v) > 256:
                raise ValueError(f"undeclared or invalid parameter override: {k}")
            if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in v) or any(tok in v for tok in ("{{", "{%", "{#", "${")):
                raise ValueError(f"forbidden characters in parameter override: {k}")
            params[k] = v
    return bind_sql_parameters(sql, params)


def classify_run_type(run_id: str, airflow_run_type: str = "") -> str:
    if run_id.startswith("scheduled__") or airflow_run_type == "scheduled":
        return "SCHEDULED"
    if run_id.startswith("asset_triggered__") or airflow_run_type == "asset_triggered":
        return "ASSET"
    if run_id.startswith("backfill__") or airflow_run_type == "backfill":
        return "BACKFILL"
    if run_id.startswith(("uqp_run-", "manual__")) or airflow_run_type == "manual":
        return "MANUAL"
    raise RuntimeError(f"Unsupported Airflow run_id/run_type: {run_id!r} / {airflow_run_type!r}")


def execute_trino_sql(task: dict, sql: str, release: dict, *, deadline: float) -> dict:
    """Execute one approved Trino SQL task against uqp-gateway using the bound ETL service JWT."""
    if task.get("engine") != "TRINO":
        raise RuntimeError(f"Unsupported task engine for direct Trino executor: {task.get('engine')}")
    jwt_token = _read_service_jwt(release)
    gw_url = os.environ.get("UQP_GATEWAY_ANALYTIC_URL", "").strip()
    if not gw_url:
        raise RuntimeError("UQP_GATEWAY_ANALYTIC_URL is not configured")
    require_https = os.environ.get("UQP_ALLOW_INSECURE_GATEWAY_HTTP", "").strip().lower() != "true"
    gw_origin, gw_parts = _parse_origin(gw_url, require_https=require_https)
    if gw_parts.query:
        raise ValueError("Invalid UQP gateway address")
    base_path = gw_parts.path.rstrip("/")
    statement_prefix = base_path + "/v1/statement/"

    post_headers = {
        "Authorization": "Bearer " + jwt_token,
        "Content-Type": "text/plain; charset=utf-8",
        "X-Trino-Client-Tags": "uqp.wl=ETL",
        "X-Uqp-Read-Only": "true" if task.get("readOnly") is True else "false",
    }
    for key, hdr in TARGET_HEADERS.items():
        val = str(task.get(key, "")).strip()
        if val:
            post_headers[hdr] = val
    auth_headers = {"Authorization": "Bearer " + jwt_token}

    def _open_conn(timeout_sec: float) -> http.client.HTTPConnection:
        host, port = gw_origin
        if gw_parts.scheme == "https":
            return http.client.HTTPSConnection(host, port, timeout=timeout_sec, context=_ssl_context())
        return http.client.HTTPConnection(host, port, timeout=timeout_sec)

    def _cancel_query(cancel_path: str | None) -> None:
        if not cancel_path:
            return
        try:
            conn = _open_conn(3.0)
            try:
                conn.request("DELETE", cancel_path, headers=auth_headers)
                resp = conn.getresponse()
                resp.read(4096)
            finally:
                conn.close()
        except Exception:
            log.warning("Failed to send DELETE cancel for Trino statement on timeout/error")

    def _call(method: str, path: str, body: bytes | None = None) -> dict:
        for backoff in (0.0, 0.2, 0.5, 1.0):
            if backoff > 0:
                rem_sleep = deadline - time.monotonic()
                if rem_sleep <= 0:
                    raise TimeoutError("Approved UQP job timeout exceeded")
                time.sleep(min(backoff, rem_sleep))
            rem = deadline - time.monotonic()
            if rem <= 0:
                raise TimeoutError("Approved UQP job timeout exceeded")
            conn = _open_conn(max(0.05, min(30.0, rem)))
            try:
                req_path = path if (base_path and path.startswith(base_path + "/")) else base_path + path
                conn.request(method, req_path, body=body, headers=post_headers if body is not None else auth_headers)
                resp = conn.getresponse()
                raw = resp.read(MAX_TRINO_PAGE_BYTES + 1)
                if len(raw) > MAX_TRINO_PAGE_BYTES:
                    raise RuntimeError("UQP Trino response page exceeded maximum size limit")
                if resp.status == 503:
                    continue
                if resp.status != 200:
                    raise RuntimeError(f"UQP gateway returned HTTP {resp.status}")
                page = json.loads(raw.decode("utf-8"))
                if not isinstance(page, dict):
                    raise RuntimeError("Invalid UQP Trino response page")
                if page.get("error") is not None:
                    raise RuntimeError("UQP Trino query execution failed")
                return page
            finally:
                conn.close()
        raise RuntimeError("UQP gateway returned HTTP 503 after retries")

    page = _call("POST", "/v1/statement", sql.encode("utf-8"))
    query_id = page.get("id")
    if not isinstance(query_id, str) or not QUERY_ID_RE.fullmatch(query_id):
        raise RuntimeError("Missing or invalid Trino query ID")
    rows = 0
    prev_uri: str | None = None
    active_next_path: str | None = None
    try:
        while True:
            if page.get("id") != query_id:
                raise RuntimeError("Trino query ID changed during pagination")
            data = page.get("data")
            if data is not None:
                if not isinstance(data, list):
                    raise RuntimeError("Invalid Trino data page")
                rows += len(data)
            next_uri = page.get("nextUri")
            if not next_uri:
                return {"status": "SUCCEEDED", "queryId": query_id, "rows": rows}
            next_origin, next_parts = _parse_origin(str(next_uri), require_https=require_https)
            if (next_origin != gw_origin
                    or not next_parts.path.startswith(statement_prefix)
                    or ".." in next_parts.path
                    or str(next_uri) == prev_uri):
                raise RuntimeError("Invalid Trino pagination nextUri")
            prev_uri = str(next_uri)
            active_next_path = next_parts.path + (f"?{next_parts.query}" if next_parts.query else "")
            if deadline - time.monotonic() <= 0:
                raise TimeoutError("Approved UQP job timeout exceeded")
            page = _call("GET", active_next_path)
            if page.get("nextUri"):
                rem_pause = deadline - time.monotonic()
                if rem_pause > 0:
                    time.sleep(min(0.2, rem_pause))
    except Exception:
        _cancel_query(active_next_path)
        raise


def _execute_factory_task(binding: dict, index: int) -> None:
    from airflow.sdk import get_current_context

    context = get_current_context()
    dag_run = context["dag_run"]
    run_id = dag_run.run_id
    run_kind = classify_run_type(run_id, getattr(dag_run, "run_type", "") or "")
    expected_dag = dag_id_for(binding)
    if dag_run.dag_id != expected_dag:
        raise RuntimeError("Task DAG mismatch")

    releases = load_releases_cached()
    matched = [r for r in releases if all(r.get(k) == binding[k] for k in BINDING_FIELDS)]
    if len(matched) != 1:
        raise RuntimeError("Approved UQP release is no longer active")
    release = matched[0]
    if run_kind in ("SCHEDULED", "ASSET") and not release.get("enabled"):
        raise RuntimeError("Scheduled/Asset UQP release is disabled")

    task = release["tasks"][index]
    attempt = getattr(context.get("ti"), "try_number", 1)
    max_retries = release["maxRetries"] if task.get("readOnly") is True else 0
    if isinstance(attempt, int) and attempt > 1 + max_retries:
        raise RuntimeError("Attempt exceeds approved retry limit")

    conf = (dag_run.conf or {}) if run_kind in ("MANUAL", "BACKFILL") else {}
    when = context.get("data_interval_end") or context.get("logical_date") or getattr(dag_run, "start_date", None)
    sql = render_task_sql(release, index, run_type=run_kind, when=when, conf=conf)
    deadline = time.monotonic() + int(release["timeoutSec"])
    result = execute_trino_sql(task, sql, release, deadline=deadline)
    log.info("UQP job=%s task=%s kind=%s queryId=%s rows=%s", release["jobId"], index, run_kind, result["queryId"], result["rows"])


CRON_PRESETS = {
    "@hourly": "0 * * * *",
    "@daily": "0 0 * * *",
    "@weekly": "0 0 * * 0",
    "@monthly": "0 0 1 * *",
    "@quarterly": "0 0 1 1,4,7,10 *",
    "@yearly": "0 0 1 1 *",
    "@annually": "0 0 1 1 *",
}


def _normalize_cron(cron: str) -> str:
    clean = (cron or "").strip()
    return CRON_PRESETS.get(clean.lower(), clean)


def _build_schedule(cron: str, tz: str, assets_meta: dict):
    from airflow.timetables.trigger import CronTriggerTimetable

    cron_clean = _normalize_cron(cron)
    input_uris = assets_meta.get("assetInputUris") or []
    timetable = None
    if cron_clean:
        if cron_clean.lower() in {"@once", "@continuous"}:
            if input_uris:
                raise ValueError(f"Schedule preset {cron_clean} cannot be combined with Asset triggers")
            timetable = cron_clean.lower()
        else:
            timetable = CronTriggerTimetable(cron_clean, timezone=tz)
    if not input_uris:
        return timetable
    from airflow.sdk import Asset

    logic = assets_meta.get("assetLogic", "ALL")
    assets = [Asset(uri) for uri in input_uris]
    asset_sched = reduce(_op.and_ if logic == "ALL" else _op.or_, assets)
    if timetable is None:
        return asset_sched
    from airflow.timetables.assets import AssetOrTimeSchedule

    return AssetOrTimeSchedule(timetable=timetable, assets=asset_sched)


def build_dag(release: dict):
    """Build one native Airflow 3.4.1 DAG object for an approved Workspace release."""
    import pendulum
    from airflow.sdk import DAG
    from airflow.providers.standard.operators.python import PythonOperator

    validate_release(release)
    tz = release["timezone"]
    assets_meta = _extract_assets(release.get("triggerConfig"), release["tenant"])
    schedule = _build_schedule(release["scheduleCron"], tz, assets_meta) if release.get("enabled") else None
    binding = {k: release[k] for k in BINDING_FIELDS}
    max_conc = int(release.get("maxConcurrentRuns", 1))
    did = dag_id_for(release)
    tags = [
        "uqp",
        "uqp-managed",
        f"uqp-tenant:{release['tenant']}",
        f"uqp-job:{release['jobId']}",
        f"uqp-sha256:{release['payloadSha256']}",
    ]
    dag_params = dict(release.get("parameters") or {})
    with DAG(
        dag_id=did,
        dag_display_name=f"[UQP] {release['jobId']}",
        start_date=pendulum.datetime(2020, 1, 1, tz=tz),
        schedule=schedule,
        catchup=False,
        max_active_runs=max_conc,
        is_paused_upon_creation=False,
        tags=tags,
        params=dag_params,
        dagrun_timeout=timedelta(seconds=int(release["timeoutSec"])),
    ) as dag:
        tasks = release["tasks"]
        parents = _resolve_parents(tasks)
        nodes = []
        for i, task in enumerate(tasks):
            tid = "node_" + task["taskKey"] if "taskKey" in task else f"step_{i + 1}"
            retries = int(release["maxRetries"]) if task.get("readOnly") is True else 0
            nodes.append(
                PythonOperator(
                    task_id=tid,
                    python_callable=_execute_factory_task,
                    op_kwargs={"binding": binding, "index": i},
                    do_xcom_push=False,
                    retries=retries,
                    retry_delay=timedelta(seconds=30),
                )
            )
        has_children = set()
        for i, deps in enumerate(parents):
            for p in deps:
                nodes[p] >> nodes[i]
                has_children.add(p)

        output_uris = assets_meta.get("assetOutputUris") or []
        if output_uris:
            from airflow.sdk import Asset
            from airflow.providers.standard.operators.empty import EmptyOperator

            emit = EmptyOperator(
                task_id="emit_uqp_assets",
                trigger_rule="all_success",
                outlets=[Asset(uri) for uri in output_uris],
            )
            for i, node in enumerate(nodes):
                if i not in has_children:
                    node >> emit
    return dag


def register_dags(target_globals: dict) -> list[str]:
    """Entry point invoked when Airflow's DAG Processor imports this file."""
    created: list[str] = []
    for release in load_releases_cached():
        try:
            dag = build_dag(release)
            target_globals[dag.dag_id] = dag
            created.append(dag.dag_id)
        except Exception as exc:
            log.warning("Failed to build UQP DAG for job %s: %s", release.get("jobId"), exc)
    return created


if os.environ.get("UQP_FACTORY_AUTOLOAD", "true").lower() == "true" and os.environ.get("UQP_WORKSPACE_URL"):
    register_dags(globals())
