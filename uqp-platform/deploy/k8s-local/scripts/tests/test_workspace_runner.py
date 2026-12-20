"""Run the deployed Airflow callbacks against local snapshots, without starting a scheduler."""
import ast
import hashlib
import importlib.util
import json
import os
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock, patch


class WorkspaceRunnerTest(unittest.TestCase):
    def setUp(self):
        self.nodes = {}
        self.dag = MagicMock()
        self.context = Mock()
        self.execute = Mock(return_value={"status": "SUCCEEDED", "queryId": "q1", "rows": 2})

        def operator(**kwargs):
            node = MagicMock()
            node.options = kwargs
            self.nodes[kwargs["task_id"]] = node
            return node

        # Stub just the Airflow SDK and the network boundary. Load the actual DAG builders and callables.
        modules = {
            "pendulum": SimpleNamespace(datetime=Mock()),
            "airflow.sdk": SimpleNamespace(DAG=self.dag, get_current_context=self.context),
            "airflow.providers.standard.operators.python": SimpleNamespace(PythonOperator=operator),
            "airflow.timetables.trigger": SimpleNamespace(CronTriggerTimetable=lambda cron, timezone: (cron, timezone)),
            "execute": SimpleNamespace(execute=self.execute),
        }
        path = Path(__file__).resolve().parents[2] / "airflow3/hosted.py"
        spec = importlib.util.spec_from_file_location("local_hosted", path)
        self.hosted = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, modules):
            spec.loader.exec_module(self.hosted)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.hosted.SNAPSHOT = Path(directory.name) / "releases.json"

        self.binding = {"tenant": "terminal", "jobId": "job-1", "approvalId": "apr-1", "payloadSha256": "a" * 64}
        self.principal = {"servicePrincipalId": "sp-1", "servicePrincipalClientId": "terminal-runner"}
        self.conf = {**self.binding, **self.principal, "runId": "run-1", "businessDate": "2026-12-09"}
        self.release = {
            **self.binding, **self.principal, "dagId": "uqp_workspace_runner", "enabled": True,
            "scheduleCron": "0 1 * * *", "timezone": "Asia/Shanghai", "timeoutSec": 90, "maxRetries": 2,
            "tasks": [
                {"name": key, "taskKey": key, "dependsOn": parents, "businessDateOffsetDays": -1,
                 "engine": "TRINO", "sql": "SELECT DATE '${business_date}'", "readOnly": True}
                for key, parents in [("report", ["check", "extract"]), ("check", []), ("extract", [])]
            ],
        }
        self.day_end = datetime(2026, 12, 14, 17, tzinfo=timezone.utc)
        self.write_snapshot(self.release)
        self.run_context("uqp_workspace_runner", "uqp_run-1", self.conf)

    def run_context(self, dag_id, run_id, conf, attempt=1):
        self.context.return_value = {
            "dag_run": SimpleNamespace(dag_id=dag_id, run_id=run_id, conf=conf),
            "ti": SimpleNamespace(try_number=attempt),
            "data_interval_end": self.day_end,
        }

    def write_snapshot(self, *releases):
        self.hosted.SNAPSHOT.write_text(json.dumps({"releases": releases}), encoding="utf-8")

    def test_schedule_binds_approved_graph_and_uses_local_day_at_interval_end(self):
        self.hosted.scheduled_dag(self.release)
        dag_id = "uqp_" + hashlib.sha256(b"terminal/job-1/apr-1/" + b"a" * 64).hexdigest()[:32]
        args = self.dag.call_args.kwargs
        self.assertEqual(args["dag_id"], dag_id)
        self.assertEqual(args["schedule"], ("0 1 * * *", "Asia/Shanghai"))
        self.assertEqual(args["max_active_runs"], 1)
        self.assertEqual(args["dagrun_timeout"], timedelta(seconds=90))
        self.assertFalse(args["catchup"])
        self.assertIn("uqp-sha256:" + self.binding["payloadSha256"], args["tags"])
        for key in ("check", "extract"):
            self.nodes[key].__rshift__.assert_called_once_with(self.nodes["report"])
        options = self.nodes["report"].options
        self.assertEqual(options["op_kwargs"], {"binding": self.binding, "index": 0})
        self.assertFalse(options["do_xcom_push"])
        self.assertEqual(options["retries"], 2)
        # The scheduler uses 01:00 on Dec 15 in Shanghai, not Dec 14 UTC or a manual override.
        self.run_context(dag_id, "scheduled__2026-12-14T17:00:00+00:00", self.conf)
        options["python_callable"](**options["op_kwargs"])
        self.execute.assert_called_once()
        task, release = self.execute.call_args.args
        self.assertEqual(task["taskKey"], "report")
        self.assertEqual(task["sql"], "SELECT DATE '2026-12-14'")
        self.assertEqual(release["servicePrincipalClientId"], self.principal["servicePrincipalClientId"])

    def test_only_explicitly_read_only_tasks_inherit_retries_in_graph_and_serial_dags(self):
        path = Path(__file__).resolve().parents[2] / "airflow3/sync_releases.py"
        spec = importlib.util.spec_from_file_location("local_sync", path)
        sync = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(sync)
        scope = {"tenant": self.release["tenant"], **self.principal}
        for graph in (True, False):
            tasks = []
            flags = [{"readOnly": flag} for flag in (True, False, None, 1, "true", "secret")] + [{}]
            for index, fields in enumerate(flags):
                task = {"sql": "SELECT classified", "token": "credential", **fields}
                if graph:
                    task.update(taskKey=f"t{index}", dependsOn=[] if not index else ["t0"])
                tasks.append(task)
            files = sync._render({"releases": [{**self.release, "tasks": tasks}]}, scope)
            source, = files.values()
            meta = ast.literal_eval(ast.parse(source).body[-1].value.args[0])
            self.assertNotIn(b"SELECT", source)
            self.assertNotIn(b"credential", source)
            self.assertNotIn(b"secret", source)
            self.assertNotIn(b"terminal-runner", source)
            self.nodes.clear()
            self.hosted.scheduled_dag(meta)
            self.assertEqual([n.options["retries"] for n in self.nodes.values()], [2, 0, 0, 0, 0, 0, 0])
            for index, node in enumerate(self.nodes.values()):
                self.assertEqual(node.options["op_kwargs"], {"binding": self.binding, "index": index})

    def test_scheduled_write_with_lost_receipt_is_not_replayed_even_by_an_old_dag(self):
        dag_id = self.hosted.dag_name(self.binding)
        self.release["tasks"][0].update(readOnly=False, sql="INSERT INTO ops.report SELECT 1")
        self.write_snapshot(self.release)
        conf = {"readOnly": True, "maxRetries": 5, "tasks": [{"readOnly": True}]}
        self.run_context(dag_id, "scheduled__1", conf)
        self.execute.side_effect = TimeoutError("unknown outcome")
        with self.assertRaises(TimeoutError):
            self.hosted._scheduled(self.binding, 0)
        self.run_context(dag_id, "scheduled__1", conf, attempt=2)
        with self.assertRaisesRegex(RuntimeError, "retry policy"):
            self.hosted._scheduled(self.binding, 0)
        self.execute.assert_called_once()

    def test_scheduled_attempt_must_be_known_and_within_the_approved_budget(self):
        dag_id = self.hosted.dag_name(self.binding)
        for attempt in (1, 2, 3):
            self.run_context(dag_id, "scheduled__1", {}, attempt=attempt)
            self.hosted._scheduled(self.binding, 0)
        for attempt in (None, 0, True, "1", 4):
            self.run_context(dag_id, "scheduled__1", {"maxRetries": 5}, attempt=attempt)
            with self.subTest(attempt=attempt), self.assertRaisesRegex(RuntimeError, "retry policy"):
                self.hosted._scheduled(self.binding, 0)
        self.assertEqual(self.execute.call_count, 3)

    def test_manual_uses_only_approved_tasks_in_dependency_order_with_final_business_date(self):
        self.hosted.manual_dag()
        self.assertIsNone(self.dag.call_args.kwargs["schedule"])
        check, run = self.nodes["validate_and_authorize"], self.nodes["execute_uqp_workload"]
        self.assertEqual(run.options["retries"], 0)
        check.__rshift__.assert_called_once_with(run)
        self.conf.update({"tasks": [{"sql": "SELECT 999"}], "sql": "SELECT 987", "bearerToken": "ignored"})
        check.options["python_callable"](**check.options["op_kwargs"])
        self.execute.assert_not_called()
        run.options["python_callable"]()
        self.assertEqual([c.args[0]["taskKey"] for c in self.execute.call_args_list], ["check", "extract", "report"])
        for task, release in (c.args for c in self.execute.call_args_list):
            self.assertEqual(task["sql"], "SELECT DATE '2026-12-09'")
            self.assertIn(task, release["tasks"])
            self.assertEqual(release["servicePrincipalId"], "sp-1")
            self.assertNotIn("bearerToken", release)

    def test_legacy_serial_tasks_stop_on_first_failure(self):
        tasks = [{"name": name, "engine": "TRINO", "sql": "SELECT 1"} for name in ("first", "last")]
        self.write_snapshot({**self.release, "tasks": tasks})
        self.conf.pop("businessDate")
        self.execute.side_effect = RuntimeError("upstream failure")
        with self.assertRaisesRegex(RuntimeError, "upstream failure"):
            self.hosted._manual()
        self.execute.assert_called_once()
        self.assertEqual(self.execute.call_args.args[0], tasks[0])

    def test_manual_rechecks_approval_and_snapshot_freshness_between_nodes(self):
        def expire():
            os.utime(self.hosted.SNAPSHOT, (1, 1))

        for update in (lambda: self.write_snapshot(), expire,
                       lambda: self.write_snapshot({**self.release, "timeoutSec": 300})):
            self.write_snapshot(self.release)
            self.execute.reset_mock()
            self.execute.side_effect = lambda *a, **kw: update() or self.execute.return_value
            with self.subTest(update=update), self.assertRaises(RuntimeError):
                self.hosted._manual()
            self.execute.assert_called_once()
            self.assertEqual(self.execute.call_args.args[0]["taskKey"], "check")

    def test_manual_uses_one_approved_deadline_including_elapsed_dag_time(self):
        self.conf["timeoutSec"] = 3600
        run = self.context.return_value["dag_run"]
        clock = Mock()
        clock.time.return_value = time.time()
        run.start_date = datetime.fromtimestamp(clock.time.return_value - 30, timezone.utc)
        clock.monotonic.return_value = 100

        def work(task, release, *, deadline):
            self.assertAlmostEqual(deadline, 160, places=5)
            clock.monotonic.return_value += 31
            return self.execute.return_value

        self.execute.side_effect = work
        with patch.object(self.hosted, "time", clock), self.assertRaises(TimeoutError):
            self.hosted._manual()
        self.assertEqual(self.execute.call_count, 2)

    def test_expired_manual_run_submits_nothing(self):
        self.context.return_value["dag_run"].start_date = datetime.now(timezone.utc) - timedelta(seconds=100)
        for validate_only in (True, False):
            with self.assertRaises(TimeoutError):
                self.hosted._manual(validate_only=validate_only)
        self.execute.assert_not_called()

    def test_manual_rejects_unbound_sql_and_each_mismatched_identity_or_version_field(self):
        overrides = [{"runId": "run-1", "tasks": [{"sql": "SELECT 999"}]}]
        overrides.extend({**self.conf, key: "other"} for key in (*self.binding, *self.principal, "runId"))
        for conf in overrides:
            with self.subTest(conf=conf), self.assertRaises(RuntimeError):
                self.run_context("uqp_workspace_runner", "uqp_run-1", conf)
                self.hosted._manual()
        self.execute.assert_not_called()

    def test_timetable_rejects_non_scheduler_runs_wrong_dag_and_paused_or_replaced_versions(self):
        dag_id = self.hosted.dag_name(self.binding)
        for dag, run in [(dag_id, "manual__1"), ("uqp_other", "scheduled__1")]:
            self.run_context(dag, run, {})
            with self.assertRaises(RuntimeError):
                self.hosted._scheduled(self.binding, 0)
        self.run_context(dag_id, "scheduled__1", {})
        for changes in ({"enabled": False}, {"approvalId": "new"}, {"payloadSha256": "f" * 64}, {"dagId": "other"}):
            self.write_snapshot({**self.release, **changes})
            with self.subTest(changes=changes), self.assertRaises(RuntimeError):
                self.hosted._scheduled(self.binding, 0)
        self.execute.assert_not_called()

    def test_execution_rechecks_revocation_after_validation_and_rejects_ambiguous_snapshots(self):
        self.hosted._manual(validate_only=True)
        for snapshot in ((), (self.release, self.release)):
            self.write_snapshot(*snapshot)
            with self.assertRaises(RuntimeError):
                self.hosted._manual()
        self.execute.assert_not_called()

    def test_expired_or_future_snapshot_cannot_authorize_manual_or_scheduled_execution(self):
        for age in (120, -30):
            timestamp = time.time() - age
            os.utime(self.hosted.SNAPSHOT, (timestamp, timestamp))
            self.run_context("uqp_workspace_runner", "uqp_run-1", self.conf)
            with self.assertRaisesRegex(RuntimeError, "updates unavailable"):
                self.hosted._manual()
            self.run_context(self.hosted.dag_name(self.binding), "scheduled__1", {})
            with self.assertRaisesRegex(RuntimeError, "updates unavailable"):
                self.hosted._scheduled(self.binding, 0)
        self.execute.assert_not_called()

    def test_invalid_business_dates_and_inconsistent_offsets_do_not_execute(self):
        for day in ("2026-02-29", "2026-1-1", 20261209):
            self.run_context("uqp_workspace_runner", "uqp_run-1", {**self.conf, "businessDate": day})
            with self.assertRaises(ValueError):
                self.hosted._manual()
        self.run_context("uqp_workspace_runner", "uqp_run-1", self.conf)
        for offsets in ((-32, -32, -32), (0, -1, -1), (1, 1, 1)):
            for task, offset in zip(self.release["tasks"], offsets):
                task["businessDateOffsetDays"] = offset
            self.write_snapshot(self.release)
            with self.assertRaises(ValueError):
                self.hosted._manual()
        self.execute.assert_not_called()

    def test_rejects_unsupported_or_cyclic_tasks(self):
        for override in ({"engine": "SPARK"}, {"quality": {"ruleKey": "check"}}):
            tasks = [{**self.release["tasks"][0], **override}]
            self.write_snapshot({**self.release, "tasks": tasks})
            with self.assertRaises(RuntimeError):
                self.hosted._manual()
        self.release["tasks"][1]["dependsOn"] = ["report"]
        self.release["tasks"][2]["dependsOn"] = ["report"]
        self.write_snapshot(self.release)
        with self.assertRaisesRegex(ValueError, "Cyclic dependency"):
            self.hosted._manual()
        self.execute.assert_not_called()

    def test_scheduled_dag_applies_approved_max_active_runs_and_safe_parameter_binding(self):
        param_tasks = [{"name": "agg", "engine": "TRINO", "readOnly": True,
                        "sql": "SELECT * FROM t WHERE region = '${region}' LIMIT ${limit}"}]
        rel = {**self.release, "maxConcurrentRuns": 3, "parameters": {"region": "cn-east", "limit": "50"},
               "tasks": param_tasks}
        self.write_snapshot(rel)
        self.hosted.scheduled_dag(rel)
        self.assertEqual(self.dag.call_args.kwargs["max_active_runs"], 3)

        # Scheduled run uses frozen defaults deterministically
        dag_id = self.hosted.dag_name(self.binding)
        self.run_context(dag_id, "scheduled__2026-12-14T17:00:00+00:00", {})
        self.hosted._scheduled(self.binding, 0)
        task, bound_rel = self.execute.call_args.args
        self.assertEqual(task["sql"], "SELECT * FROM t WHERE region = 'cn-east' LIMIT  50 ")
        self.assertEqual(bound_rel["parameters"], {"region": "cn-east", "limit": "50"})

        # Manual run allows declared override with single-quote escaping, rejects undeclared override
        self.execute.reset_mock()
        manual_conf = {**self.binding, **self.principal, "runId": "run-1",
                       "parameters": {"region": "o'hare", "limit": "10"}}
        self.run_context("uqp_workspace_runner", "uqp_run-1", manual_conf)
        self.hosted._manual()
        self.assertEqual(self.execute.call_args.args[0]["sql"],
                         "SELECT * FROM t WHERE region = 'o''hare' LIMIT  10 ")
        bad_conf = {**self.binding, **self.principal, "runId": "run-1",
                    "parameters": {"undeclared": "x"}}
        self.run_context("uqp_workspace_runner", "uqp_run-1", bad_conf)
        with self.assertRaises(ValueError):
            self.hosted._manual()

    def test_scheduled_dag_supports_airflow3_assets_outlets_and_asset_triggered_runs(self):
        class FakeAsset:
            def __init__(self, uri):
                self.uri = uri
            def __and__(self, other):
                return ("AND", self, other)
            def __or__(self, other):
                return ("OR", self, other)

        empties = []
        def fake_empty(**kw):
            node = MagicMock()
            node.options = kw
            empties.append(node)
            return node

        extra_modules = {
            "airflow.sdk": SimpleNamespace(DAG=self.dag, get_current_context=self.context, Asset=FakeAsset),
            "airflow.providers.standard.operators.empty": SimpleNamespace(EmptyOperator=fake_empty),
            "airflow.timetables.assets": SimpleNamespace(AssetOrTimeSchedule=lambda timetable, assets: ("HYBRID", timetable, assets)),
        }
        meta = {
            **self.release,
            "scheduleCron": "0 6 * * *",
            "assetInputUris": ["uqp://terminal/table/iceberg.ods.orders", "uqp://terminal/table/iceberg.ods.customers"],
            "assetLogic": "ALL",
            "assetOutputUris": ["uqp://terminal/table/iceberg.dwd.order_fact"],
        }
        with patch.dict(sys.modules, extra_modules):
            self.hosted.scheduled_dag(meta)
        sched = self.dag.call_args.kwargs["schedule"]
        self.assertEqual(sched[0], "HYBRID")
        self.assertEqual(sched[1], ("0 6 * * *", "Asia/Shanghai"))
        self.assertEqual(sched[2][0], "AND")
        self.assertEqual(len(empties), 1)
        self.assertEqual(empties[0].options["task_id"], "emit_uqp_assets")
        self.assertEqual(empties[0].options["trigger_rule"], "all_success")
        self.assertEqual([a.uri for a in empties[0].options["outlets"]], ["uqp://terminal/table/iceberg.dwd.order_fact"])
        self.nodes["report"].__rshift__.assert_called_with(empties[0])

        # Verify asset_triggered__ run falls back to logical_date when data_interval_end is None
        dag_id = self.hosted.dag_name(self.binding)
        self.context.return_value = {
            "dag_run": SimpleNamespace(dag_id=dag_id, run_id="asset_triggered__2026-12-14T17:00:00+00:00", conf={}),
            "ti": SimpleNamespace(try_number=1),
            "data_interval_end": None,
            "logical_date": self.day_end,
        }
        self.hosted._scheduled(self.binding, 0)
        self.assertEqual(self.execute.call_args.args[0]["sql"], "SELECT DATE '2026-12-14'")
