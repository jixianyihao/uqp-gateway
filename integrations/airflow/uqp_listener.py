"""Lightweight Apache Airflow 3.4.1 Listener Plugin for real-time UQP Workspace status push.

Drop this file into Airflow 3's ``plugins/`` directory. Whenever a DAG Run or Task Instance transitions
state (running / success / failed), this listener sends a short-timeout (3s) scalar-only event to
``POST {UQP_WORKSPACE_URL}/ws/api/v1/internal/etl/events`` authenticated by the scoped runner bearer
token. It NEVER transmits SQL text, logs, or personal credentials, and NEVER fails an Airflow task if
Workspace is temporarily unreachable (HostedRunSync provides background reconciliation fallback).

Environment variables:
  UQP_WORKSPACE_URL          Base URL of uqp-workspace
  UQP_RUNNER_TOKEN_FILE      Path to scoped runner bearer token (default /etc/uqp/hosted/token)
  UQP_RUNNER_SCOPE_DIR       Dir containing tenant & client-id (default /etc/uqp/runner)
  UQP_CA_CERT_FILE           Optional PEM CA bundle for internal TLS
  UQP_LISTENER_ALL_DAGS      Set "true" to also push events for externally bound native Airflow DAGs
"""
from __future__ import annotations

import http.client
import json
import logging
import os
from pathlib import Path
import re
import ssl
from urllib.parse import urlsplit

log = logging.getLogger(__name__)

EVENTS_PATH = "/ws/api/v1/internal/etl/events"
DEFAULT_TOKEN_FILE = "/etc/uqp/hosted/token"
DEFAULT_RUNNER_DIR = "/etc/uqp/runner"
TIMEOUT_SEC = 3

try:
    from airflow.listeners import hookimpl
    from airflow.plugins_manager import AirflowPlugin
except ImportError:  # Allows standalone unit tests without Airflow installed
    def hookimpl(fn):
        return fn

    class AirflowPlugin:  # type: ignore[no-redef]
        pass


def _iso(value) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    iso = getattr(value, "isoformat", None)
    return iso() if callable(iso) else str(value)


def _should_forward(dag_id: str, tags=None, scope_tenant: str | None = None) -> bool:
    if not dag_id:
        return False
    tag_names: set[str] = set()
    if tags:
        for tag in tags:
            name = tag if isinstance(tag, str) else getattr(tag, "name", "")
            if name:
                tag_names.add(name)
    tenant_tags = [t for t in tag_names if t.startswith("uqp-tenant:")]
    if tenant_tags and scope_tenant and f"uqp-tenant:{scope_tenant}" not in tenant_tags:
        return False
    if os.environ.get("UQP_LISTENER_ALL_DAGS", "false").lower() == "true":
        return True
    if dag_id.startswith("uqp_"):
        return True
    if "uqp" in tag_names or "uqp-managed" in tag_names:
        return True
    return False


def _extract_tags(obj) -> list | None:
    if obj is None:
        return None
    dag_obj = getattr(obj, "dag", None)
    if dag_obj is not None and getattr(dag_obj, "tags", None):
        return getattr(dag_obj, "tags", None)
    task_obj = getattr(obj, "task", None)
    task_dag = getattr(task_obj, "dag", None) if task_obj is not None else None
    if task_dag is not None and getattr(task_dag, "tags", None):
        return getattr(task_dag, "tags", None)
    return getattr(obj, "tags", None)


def build_dag_run_event(dag_run, state: str, scope: dict[str, str]) -> dict | None:
    """Project strictly scalar metadata for a DAG Run transition. No SQL, logs, or credentials."""
    dag_id = str(getattr(dag_run, "dag_id", "") or "")
    dag_run_id = str(getattr(dag_run, "run_id", "") or "")
    if not dag_id or not dag_run_id:
        return None
    tags = _extract_tags(dag_run)
    if not _should_forward(dag_id, tags, scope.get("tenant")):
        return None
    return {
        "tenant": scope["tenant"],
        "servicePrincipalClientId": scope["servicePrincipalClientId"],
        "eventType": "DAG_RUN",
        "dagId": dag_id,
        "dagRunId": dag_run_id,
        "runType": str(getattr(dag_run, "run_type", "") or ""),
        "state": state,
        "logicalDate": _iso(getattr(dag_run, "logical_date", None)),
        "dataIntervalEnd": _iso(getattr(dag_run, "data_interval_end", None)),
        "startDate": _iso(getattr(dag_run, "start_date", None)),
        "endDate": _iso(getattr(dag_run, "end_date", None)),
    }


def build_task_instance_event(task_instance, state: str, scope: dict[str, str]) -> dict | None:
    """Project strictly scalar metadata for a Task Instance transition (supports Airflow 3 RuntimeTaskInstance)."""
    dag_id = str(getattr(task_instance, "dag_id", "") or "")
    dag_run_id = str(getattr(task_instance, "run_id", "") or "")
    task_id = str(getattr(task_instance, "task_id", "") or "")
    if not dag_id or not dag_run_id or not task_id:
        return None
    dag_run = getattr(task_instance, "dag_run", None)
    tags = _extract_tags(dag_run) or _extract_tags(task_instance)
    if not _should_forward(dag_id, tags, scope.get("tenant")):
        return None
    dur = getattr(task_instance, "duration", None)
    start_dt = getattr(task_instance, "start_date", None)
    end_dt = getattr(task_instance, "end_date", None)
    if not isinstance(dur, (int, float)) or dur < 0:
        if start_dt is not None and end_dt is not None:
            try:
                delta = (end_dt - start_dt).total_seconds()
                dur = delta if delta >= 0 else 0.0
            except Exception:
                dur = 0.0
        else:
            dur = 0.0
    tries = getattr(task_instance, "try_number", 1)
    return {
        "tenant": scope["tenant"],
        "servicePrincipalClientId": scope["servicePrincipalClientId"],
        "eventType": "TASK_INSTANCE",
        "dagId": dag_id,
        "dagRunId": dag_run_id,
        "taskId": task_id,
        "state": state,
        "tryNumber": int(tries) if isinstance(tries, int) and tries >= 1 else 1,
        "durationSec": float(dur),
        "startDate": _iso(start_dt),
        "endDate": _iso(end_dt),
    }


def _load_scope() -> dict[str, str]:
    root = Path(os.environ.get("UQP_RUNNER_SCOPE_DIR", DEFAULT_RUNNER_DIR))
    snap = root / "..data"
    resolved = snap.resolve(strict=True) if snap.is_symlink() else root
    return {
        "tenant": (resolved / "tenant").read_text(encoding="utf-8").strip(),
        "servicePrincipalClientId": (resolved / "client-id").read_text(encoding="utf-8").strip(),
    }


def _load_token() -> str:
    token = Path(os.environ.get("UQP_RUNNER_TOKEN_FILE", DEFAULT_TOKEN_FILE)).read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[a-zA-Z0-9_-]{32,256}", token):
        raise ValueError("invalid runner token")
    return token


def push_event(payload: dict, *, workspace_url: str | None = None, token: str | None = None) -> bool:
    """Best-effort short-timeout push; never raises to avoid impacting Airflow task execution."""
    ws_url = (workspace_url if workspace_url is not None else os.environ.get("UQP_WORKSPACE_URL", "")).strip()
    if not ws_url or not payload:
        return False
    try:
        tok = token if token is not None else _load_token()
        parts = urlsplit(ws_url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            return False
        ca = os.environ.get("UQP_CA_CERT_FILE", "").strip()
        if parts.scheme == "https":
            ctx = ssl.create_default_context(cafile=ca) if ca else ssl.create_default_context()
            conn = http.client.HTTPSConnection(parts.hostname, parts.port or 443, timeout=TIMEOUT_SEC, context=ctx)
        else:
            conn = http.client.HTTPConnection(parts.hostname, parts.port or 80, timeout=TIMEOUT_SEC)
        try:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            conn.request(
                "POST",
                parts.path.rstrip("/") + EVENTS_PATH,
                body=body,
                headers={"Authorization": "Bearer " + tok, "Content-Type": "application/json"},
            )
            resp = conn.getresponse()
            resp.read(65536)
            return 200 <= resp.status < 300
        finally:
            conn.close()
    except Exception as exc:
        log.debug("UQP listener push skipped (%s)", exc)
        return False


class UqpAirflowListener:
    """Airflow 3 listener callbacks forwarding lifecycle transitions to Workspace."""

    def _emit_dag(self, dag_run, state: str) -> None:
        try:
            scope = _load_scope()
            event = build_dag_run_event(dag_run, state, scope)
            if event:
                push_event(event)
        except Exception as exc:
            log.debug("UQP DAG listener ignored error: %s", exc)

    def _emit_task(self, task_instance, state: str) -> None:
        try:
            scope = _load_scope()
            event = build_task_instance_event(task_instance, state, scope)
            if event:
                push_event(event)
        except Exception as exc:
            log.debug("UQP Task listener ignored error: %s", exc)

    @hookimpl
    def on_dag_run_running(self, dag_run, msg: str = "") -> None:
        self._emit_dag(dag_run, "running")

    @hookimpl
    def on_dag_run_success(self, dag_run, msg: str = "") -> None:
        self._emit_dag(dag_run, "success")

    @hookimpl
    def on_dag_run_failed(self, dag_run, msg: str = "") -> None:
        self._emit_dag(dag_run, "failed")

    @hookimpl
    def on_task_instance_running(self, previous_state, task_instance) -> None:
        self._emit_task(task_instance, "running")

    @hookimpl
    def on_task_instance_success(self, previous_state, task_instance) -> None:
        self._emit_task(task_instance, "success")

    @hookimpl
    def on_task_instance_failed(self, previous_state, task_instance, error=None) -> None:
        self._emit_task(task_instance, "failed")


class UqpListenerPlugin(AirflowPlugin):
    name = "uqp_workspace_listener"
    listeners = [UqpAirflowListener()]
