"""Unit tests for the zero-sidecar UQP Airflow 3 DAG Factory and Listener plugin."""
from __future__ import annotations

from datetime import datetime, timezone
import http.server
import json
import os
from pathlib import Path
import tempfile
import threading
from types import SimpleNamespace
import unittest

import uqp_dag_factory as factory
import uqp_listener as listener


def sample_release(**overrides):
    base = {
        "tenant": "sales",
        "jobId": "job-101",
        "approvalId": "apr-202601",
        "payloadSha256": "a" * 64,
        "dagId": "uqp_workspace_runner",
        "servicePrincipalId": "sp-1",
        "servicePrincipalClientId": "svc-sales-etl",
        "enabled": True,
        "scheduleCron": "0 2 * * *",
        "timezone": "Asia/Shanghai",
        "maxRetries": 2,
        "timeoutSec": 600,
        "maxConcurrentRuns": 3,
        "parameters": {"region": "east", "limit_n": "100"},
        "triggerConfig": {
            "assetInputs": ["iceberg.ods.orders"],
            "assetLogic": "ALL",
            "assetOutputs": ["iceberg.dwd.orders_daily"],
        },
        "tasks": [
            {
                "taskKey": "extract",
                "name": "Extract Orders",
                "engine": "TRINO",
                "cid": "1",
                "catalog": "iceberg",
                "schema": "ods",
                "readOnly": True,
                "businessDateOffsetDays": -1,
                "dependsOn": [],
                "sql": "SELECT * FROM iceberg.ods.orders WHERE dt='${business_date}' AND region='${region}' LIMIT ${limit_n}",
            },
            {
                "taskKey": "publish",
                "name": "Publish DWD",
                "engine": "TRINO",
                "cid": "1",
                "catalog": "iceberg",
                "schema": "dwd",
                "readOnly": False,
                "businessDateOffsetDays": -1,
                "dependsOn": ["extract"],
                "sql": "INSERT INTO iceberg.dwd.orders_daily SELECT * FROM iceberg.ods.orders WHERE dt='${business_date}'",
            },
        ],
    }
    base.update(overrides)
    return base


class TestUqpDagFactory(unittest.TestCase):
    def test_etag_304_caching_and_stale_fallback(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp) / "releases.json"
            scope = {"tenant": "sales", "servicePrincipalClientId": "svc-sales-etl"}
            calls = []

            def fetcher(ws_url, sc, tok, etag):
                calls.append(etag)
                if len(calls) == 1:
                    return 200, '"etag-v1"', {"releases": [sample_release()]}
                if len(calls) == 2:
                    return 304, '"etag-v1"', None
                raise ConnectionError("workspace restarting")

            # t=100: initial fetch (200)
            r1 = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope, token="t" * 40,
                cache_file=cache, refresh_sec=30, max_stale_sec=300, now_fn=lambda: 100.0, fetcher=fetcher,
            )
            self.assertEqual(len(r1), 1)
            self.assertEqual(calls, [""])

            # t=110: within refresh window -> 0 network calls
            r2 = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope, token="t" * 40,
                cache_file=cache, refresh_sec=30, max_stale_sec=300, now_fn=lambda: 110.0, fetcher=fetcher,
            )
            self.assertEqual(len(r2), 1)
            self.assertEqual(len(calls), 1)

            # t=140: refresh -> 304 Not Modified keeps cache fresh
            r3 = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope, token="t" * 40,
                cache_file=cache, refresh_sec=30, max_stale_sec=300, now_fn=lambda: 140.0, fetcher=fetcher,
            )
            self.assertEqual(len(r3), 1)
            self.assertEqual(calls, ["", '"etag-v1"'])

            # t=200: Workspace down -> stale fallback succeeds (age=60 <= 300)
            r4 = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope, token="t" * 40,
                cache_file=cache, refresh_sec=30, max_stale_sec=300, now_fn=lambda: 200.0, fetcher=fetcher,
            )
            self.assertEqual(len(r4), 1)

            # t=600: cache expired (>300s stale) -> returns empty
            r5 = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope, token="t" * 40,
                cache_file=cache, refresh_sec=30, max_stale_sec=300, now_fn=lambda: 600.0, fetcher=fetcher,
            )
            self.assertEqual(r5, [])

    def test_classify_all_four_run_types(self):
        self.assertEqual(factory.classify_run_type("scheduled__2026-12-01T02:00:00+08:00"), "SCHEDULED")
        self.assertEqual(factory.classify_run_type("asset_triggered__2026-12-01T02:15:00+00:00"), "ASSET")
        self.assertEqual(factory.classify_run_type("backfill__2026-11-25T00:00:00+00:00"), "BACKFILL")
        self.assertEqual(factory.classify_run_type("uqp_run-abc123456789"), "MANUAL")
        self.assertEqual(factory.classify_run_type("manual__2026-12-01T05:00:00+00:00"), "MANUAL")
        with self.assertRaises(RuntimeError):
            factory.classify_run_type("evil_run_1")

    def test_render_sql_for_scheduled_backfill_and_manual_overrides(self):
        rel = sample_release()
        when = datetime(2026, 12, 10, 2, 0, tzinfo=timezone.utc)
        # Scheduled / backfill derives T-1 in Asia/Shanghai (2026-12-10 10:00 -> 2026-12-09)
        sql_bf = factory.render_task_sql(rel, 0, run_type="BACKFILL", when=when)
        self.assertIn("dt='2026-12-09'", sql_bf)
        self.assertIn("region='east'", sql_bf)
        self.assertIn("LIMIT  100 ", sql_bf)

        # Manual override with SQL quote escaping
        sql_manual = factory.render_task_sql(
            rel, 0, run_type="MANUAL", when=when,
            conf={"businessDate": "2026-12-01", "parameters": {"region": "o'neil", "limit_n": "50"}},
        )
        self.assertIn("dt='2026-12-01'", sql_manual)
        self.assertIn("region='o''neil'", sql_manual)
        self.assertIn("LIMIT  50 ", sql_manual)

        # Reject undeclared param & non-numeric bare param & Jinja injection
        with self.assertRaises(ValueError):
            factory.render_task_sql(rel, 0, run_type="MANUAL", when=when, conf={"parameters": {"unknown": "1"}})
        with self.assertRaises(ValueError):
            factory.render_task_sql(rel, 0, run_type="MANUAL", when=when, conf={"parameters": {"limit_n": "1; DROP TABLE x"}})
        with self.assertRaises(ValueError):
            factory.render_task_sql(rel, 0, run_type="MANUAL", when=when, conf={"parameters": {"region": "{{ ds }}"}})

    def test_validate_release_rejects_cycles_and_self_asset_loop(self):
        rel = sample_release()
        factory.validate_release(rel)
        self.assertTrue(factory.dag_id_for(rel).startswith("uqp_"))
        self.assertEqual(len(factory.dag_id_for(rel)), 36)

        bad_loop = sample_release(triggerConfig={
            "assetInputs": ["iceberg.dwd.t1"],
            "assetOutputs": ["iceberg.dwd.t1"],
        })
        with self.assertRaises(ValueError):
            factory.validate_release(bad_loop)

        bad_cycle = sample_release(tasks=[
            {"taskKey": "a", "dependsOn": ["b"], "sql": "SELECT 1", "engine": "TRINO", "readOnly": True},
            {"taskKey": "b", "dependsOn": ["a"], "sql": "SELECT 1", "engine": "TRINO", "readOnly": True},
        ])
        with self.assertRaises(ValueError):
            factory.validate_release(bad_cycle)


class TestUqpAirflowListener(unittest.TestCase):
    def test_scalar_projection_and_filtering(self):
        scope = {"tenant": "sales", "servicePrincipalClientId": "svc-sales-etl"}
        uqp_run = SimpleNamespace(
            dag_id="uqp_" + "b" * 32,
            run_id="backfill__2026-12-01T00:00:00+00:00",
            run_type="backfill",
            logical_date=datetime(2026, 12, 1, 0, 0, tzinfo=timezone.utc),
            data_interval_end=datetime(2026, 12, 2, 0, 0, tzinfo=timezone.utc),
            start_date=datetime(2026, 12, 2, 0, 1, tzinfo=timezone.utc),
            end_date=datetime(2026, 12, 2, 0, 2, tzinfo=timezone.utc),
            conf={"secretSql": "SELECT * FROM secret", "token": "should-never-appear"},
            dag=SimpleNamespace(tags=["uqp"]),
        )
        ev = listener.build_dag_run_event(uqp_run, "success", scope)
        self.assertIsNotNone(ev)
        self.assertEqual(ev["eventType"], "DAG_RUN")
        self.assertEqual(ev["state"], "success")
        self.assertNotIn("conf", ev)
        self.assertNotIn("secretSql", json.dumps(ev))

        # External DAG ignored unless UQP_LISTENER_ALL_DAGS=true
        ext_run = SimpleNamespace(
            dag_id="corp_finance_etl", run_id="manual__1", run_type="manual",
            logical_date=None, data_interval_end=None, start_date=None, end_date=None,
            dag=SimpleNamespace(tags=["finance"]),
        )
        os.environ.pop("UQP_LISTENER_ALL_DAGS", None)
        self.assertIsNone(listener.build_dag_run_event(ext_run, "running", scope))
        os.environ["UQP_LISTENER_ALL_DAGS"] = "true"
        try:
            ext_ev = listener.build_dag_run_event(ext_run, "running", scope)
            self.assertIsNotNone(ext_ev)
            self.assertEqual(ext_ev["dagId"], "corp_finance_etl")
        finally:
            os.environ.pop("UQP_LISTENER_ALL_DAGS", None)

    def test_push_event_http_delivery_and_swallow_on_failure(self):
        received = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                received.append((self.path, self.headers.get("Authorization"), json.loads(self.rfile.read(length))))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"accepted":true}')

            def log_message(self, *args):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = f"http://127.0.0.1:{srv.server_address[1]}"
            ok = listener.push_event({"eventType": "DAG_RUN", "dagId": "uqp_1"}, workspace_url=url, token="k" * 40)
            self.assertTrue(ok)
            self.assertEqual(len(received), 1)
            self.assertEqual(received[0][0], listener.EVENTS_PATH)
            self.assertEqual(received[0][1], "Bearer " + "k" * 40)
        finally:
            srv.shutdown()
            srv.server_close()

        # Unreachable endpoint must return False and never raise
        self.assertFalse(listener.push_event({"eventType": "DAG_RUN"}, workspace_url="http://127.0.0.1:1", token="k" * 40))


if __name__ == "__main__":
    unittest.main()
