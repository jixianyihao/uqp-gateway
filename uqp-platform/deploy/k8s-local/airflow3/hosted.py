"""Local Airflow 3.4.1 runner. Only the approved bundle supplies SQL and dependencies."""
from __future__ import annotations

import hashlib
import json
import logging
import operator as _op
import re
import time
from datetime import date, timedelta
from functools import reduce
from pathlib import Path
from zoneinfo import ZoneInfo

import pendulum
from airflow.sdk import DAG, get_current_context
from airflow.providers.standard.operators.python import PythonOperator
from airflow.timetables.trigger import CronTriggerTimetable

from execute import execute

SNAPSHOT = Path("/opt/airflow/hosted/releases.json")
BINDING = ("tenant", "jobId", "approvalId", "payloadSha256")
RUNNER = "uqp_workspace_runner"


def dag_name(meta):
    key = "/".join(meta[field] for field in BINDING)
    return "uqp_" + hashlib.sha256(key.encode()).hexdigest()[:32]


def _release(binding, scheduled):
    # Airflow may have queued an older DAG version before an edit, revocation or pause.
    with SNAPSHOT.open("rb") as source:
        import os
        stamp = os.fstat(source.fileno()).st_mtime
        if not -5 <= time.time() - stamp <= 90:
            raise RuntimeError("Release updates unavailable")
        releases = json.load(source)["releases"]
    fields = BINDING if scheduled else (*BINDING, "servicePrincipalId", "servicePrincipalClientId")
    matches = [r for r in releases if r["dagId"] == RUNNER and
               all(binding.get(k) and binding[k] == r[k] for k in fields)]
    if len(matches) != 1 or (scheduled and not matches[0]["enabled"]):
        raise RuntimeError("No current approved release for this task")
    release = matches[0]
    if not release["tasks"] or any(t.get("engine") != "TRINO" or t.get("quality") for t in release["tasks"]):
        raise RuntimeError("The local runner only accepts approved Trino tasks without quality callbacks")
    return release


def _bind(release, when, requested=None):
    tasks = release["tasks"]
    offsets = {t.get("businessDateOffsetDays") for t in tasks}
    if offsets == {None} and not requested:
        return release
    if len(offsets) != 1 or type(offset := offsets.pop()) is not int or not -31 <= offset <= 0:
        raise ValueError("Invalid business date offset")
    if requested is not None:
        if not isinstance(requested, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", requested):
            raise ValueError("Invalid business date")
        day = date.fromisoformat(requested)
    else:
        day = when.astimezone(ZoneInfo(release["timezone"])).date() + timedelta(days=offset)
    # The Workspace release validator permits only an entire DATE literal here.
    return {**release, "tasks": [
        {**task, "sql": task["sql"].replace("${business_date}", day.isoformat())} for task in tasks
    ]}


_PARAM_VAR = re.compile(r"\$\{([a-zA-Z][a-zA-Z0-9_]{0,63})\}")
_PARAM_NUM = re.compile(r"^[+-]?[0-9]+(?:\.[0-9]+)?$")


def _bind_sql_params(sql, params):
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
            stop = n if end < 0 else end + 2
            out.append(sql[i:stop])
            i = stop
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
            if any(m.group(1) in params for m in _PARAM_VAR.finditer(ident)):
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
                full = _PARAM_VAR.fullmatch(inner)
                if full and full.group(1) in params:
                    out.append("'" + params[full.group(1)].replace("'", "''") + "'")
                    i = end
                    continue
                if any(m.group(1) in params for m in _PARAM_VAR.finditer(inner)):
                    raise ValueError("String parameter must occupy an entire single-quoted literal")
            out.append(lit)
            i = end
        elif c == "$" and i + 1 < n and sql[i + 1] == "{":
            m = _PARAM_VAR.match(sql, i)
            if m and m.group(1) in params:
                val = params[m.group(1)]
                if not _PARAM_NUM.fullmatch(val):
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


def _bind_params(release, requested=None):
    declared = release.get("parameters") or {}
    if not declared:
        if requested:
            raise ValueError("Parameters not enabled for this release")
        return release
    if not isinstance(declared, dict):
        raise ValueError("Invalid release parameters")
    params = dict(declared)
    if requested is not None:
        if not isinstance(requested, dict):
            raise ValueError("Invalid parameter overrides")
        for k, v in requested.items():
            if k not in declared or not isinstance(v, str) or len(v) > 256:
                raise ValueError("Undeclared or invalid parameter override")
            if any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in v) or any(t in v for t in ("{{", "{%", "{#", "${")):
                raise ValueError("Forbidden characters in parameter override")
            params[k] = v
    return {**release, "parameters": params, "tasks": [
        {**task, "sql": _bind_sql_params(task["sql"], params)} for task in release["tasks"]
    ]}


def _parents(tasks):
    if all("taskKey" not in task for task in tasks):
        return [[i - 1] if i else [] for i in range(len(tasks))]
    indexes = {task["taskKey"]: i for i, task in enumerate(tasks)}
    if len(indexes) != len(tasks):
        raise ValueError("Duplicate task key")
    return [[indexes[key] for key in task.get("dependsOn", [])] for task in tasks]


def _check_deadline(deadline):
    if time.monotonic() >= deadline:
        raise TimeoutError("Approved manual job timeout exceeded")


def _manual(validate_only=False):
    context = get_current_context()
    run = context["dag_run"]
    conf = run.conf or {}
    if not conf.get("runId") or run.run_id != "uqp_" + conf["runId"]:
        raise RuntimeError("Unbound manual run")
    # Count validation and queueing between operators against the same approved run budget.
    start = getattr(run, "start_date", None)
    elapsed = max(0, time.time() - start.timestamp()) if start is not None else 0
    started = time.monotonic() - elapsed
    approved = _release(conf, False)
    timeout = approved["timeoutSec"]
    if type(timeout) is not int or not 10 <= timeout <= 3600:
        raise ValueError("Invalid approved job timeout")
    deadline = started + timeout
    _check_deadline(deadline)
    release = _bind_params(_bind(approved, context.get("data_interval_end"), conf.get("businessDate")), conf.get("parameters"))
    # Never execute the API caller's task array. Only the validated local snapshot is trusted.
    if validate_only:
        logging.info("Verified approved job %s with %s tasks", release["jobId"], len(release["tasks"]))
        return
    tasks = release["tasks"]
    parents = _parents(tasks)
    done = set()
    while len(done) < len(tasks):
        i = next((k for k, deps in enumerate(parents) if k not in done and done.issuperset(deps)), None)
        if i is None:
            raise ValueError("Cyclic dependency")
        # A single operator runs the graph. Revalidate between SQL submissions without
        # switching to a new version or recalculating the manual business date.
        if done and _release(conf, False) != approved:
            raise RuntimeError("Approved release changed during manual run")
        _check_deadline(deadline)
        _run(release, i, deadline=deadline)
        _check_deadline(deadline)
        done.add(i)


def _run(release, index, *, deadline=None):
    result = execute(release["tasks"][index], release, deadline=deadline)
    logging.info("Trino job=%s task=%s state=%s queryId=%s rows=%s", release["jobId"],
                 index, result["status"], result["queryId"], result["rows"])


def _retries(meta, index):
    # A lost response may follow a committed write. Never replay a write or an unclassified task.
    return meta["maxRetries"] if meta["tasks"][index].get("readOnly") is True else 0


def _scheduled(binding, index):
    context = get_current_context()
    run = context["dag_run"]
    if run.dag_id != dag_name(binding) or not run.run_id.startswith(("scheduled__", "asset_triggered__", "backfill__")):
        raise RuntimeError("Only a scheduler-created run may execute this timetable")
    release = _release(binding, True)
    # Queued tasks may still carry retry settings from a previously serialized DAG.
    attempt = getattr(context.get("ti"), "try_number", None)
    if type(attempt) is not int or not 1 <= attempt <= 1 + _retries(release, index):
        raise RuntimeError("Scheduled attempt exceeds the approved retry policy")
    when = context.get("data_interval_end")
    if when is None and run.run_id.startswith(("asset_triggered__", "backfill__")):
        when = context.get("logical_date") or getattr(run, "start_date", None)
    _run(_bind_params(_bind(release, when)), index)


def manual_dag():
    with DAG(dag_id=RUNNER, start_date=pendulum.datetime(2026, 1, 1, tz="UTC"),
             schedule=None, catchup=False, is_paused_upon_creation=False, tags=["uqp", "manual"]) as dag:
        check = PythonOperator(task_id="validate_and_authorize", python_callable=_manual,
                               op_kwargs={"validate_only": True}, do_xcom_push=False)
        work = PythonOperator(task_id="execute_uqp_workload", python_callable=_manual, retries=0, do_xcom_push=False)
        check >> work
    return dag


def _build_schedule(cron, tz, meta):
    input_uris = meta.get("assetInputUris") or []
    cron_clean = (cron or "").strip()
    timetable = None
    if cron_clean:
        timetable = cron_clean if cron_clean in {"@once", "@continuous"} else CronTriggerTimetable(cron_clean, timezone=tz)
    if not input_uris:
        return timetable
    from airflow.sdk import Asset
    logic = meta.get("assetLogic", "ALL")
    assets = [Asset(uri) for uri in input_uris]
    asset_sched = reduce(_op.and_ if logic == "ALL" else _op.or_, assets)
    if timetable is None:
        return asset_sched
    from airflow.timetables.assets import AssetOrTimeSchedule
    return AssetOrTimeSchedule(timetable=timetable, assets=asset_sched)


def scheduled_dag(meta):
    tz = meta["timezone"]
    cron = meta["scheduleCron"]
    schedule = _build_schedule(cron, tz, meta)
    binding = {k: meta[k] for k in BINDING}
    max_conc = meta.get("maxConcurrentRuns", 1)
    if type(max_conc) is not int or not 1 <= max_conc <= 20:
        raise ValueError("Invalid approved concurrency limit")
    with DAG(dag_id=dag_name(meta), start_date=pendulum.datetime(2020, 1, 1, tz=tz),
             schedule=schedule, catchup=False, max_active_runs=max_conc, is_paused_upon_creation=False,
             tags=["uqp", "uqp-sha256:" + meta["payloadSha256"]],
             dagrun_timeout=timedelta(seconds=meta["timeoutSec"])) as dag:
        tasks = meta["tasks"]
        nodes = [
            PythonOperator(task_id=task.get("taskKey", f"step_{i + 1}"), python_callable=_scheduled,
                           op_kwargs={"binding": binding, "index": i}, do_xcom_push=False,
                           retries=_retries(meta, i), retry_delay=timedelta(seconds=30))
            for i, task in enumerate(tasks)
        ]
        parent_lists = _parents(tasks)
        has_children = set()
        for i, deps in enumerate(parent_lists):
            for parent in deps:
                nodes[parent] >> nodes[i]
                has_children.add(parent)
        output_uris = meta.get("assetOutputUris") or []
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
