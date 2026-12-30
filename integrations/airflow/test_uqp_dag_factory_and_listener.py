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
        # Scheduled / backfill derives T-1 in Asia/Shanghai (2026-12-10 10:00 -> 2026-12-09),
        # ignoring any stray conf.businessDate on BACKFILL so multi-day backfills stay per-day.
        sql_bf = factory.render_task_sql(rel, 0, run_type="BACKFILL", when=when, conf={"businessDate": "2020-01-01"})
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

        # Non-TRINO and quality callback tasks must be rejected by direct DAG factory
        bad_spark = sample_release(tasks=[
            {"taskKey": "a", "dependsOn": [], "sql": "SELECT 1", "engine": "SPARK", "readOnly": True},
        ])
        with self.assertRaises(ValueError):
            factory.validate_release(bad_spark)

        bad_quality = sample_release(tasks=[
            {"taskKey": "a", "dependsOn": [], "sql": "SELECT 1", "engine": "TRINO", "readOnly": True, "quality": {"ruleKey": "r1"}},
        ])
        with self.assertRaises(ValueError):
            factory.validate_release(bad_quality)

    def test_scope_bound_cache_cron_presets_and_crlf_jwt(self):
        self.assertEqual(factory._normalize_cron("@daily"), "0 0 * * *")
        self.assertEqual(factory._normalize_cron("@quarterly"), "0 0 1 1,4,7,10 *")
        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp) / "releases.json"
            scope_a = {"tenant": "sales", "servicePrincipalClientId": "svc-a"}
            scope_b = {"tenant": "finance", "servicePrincipalClientId": "svc-b"}
            calls = []

            def fetcher(ws_url, sc, tok, etag):
                calls.append((sc["tenant"], etag))
                rel = sample_release(tenant=sc["tenant"], servicePrincipalClientId=sc["servicePrincipalClientId"])
                return 200, f'"etag-{sc["tenant"]}"', {"releases": [rel]}

            r_a = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope_a, token="t" * 40,
                cache_file=cache, refresh_sec=60, now_fn=lambda: 100.0, fetcher=fetcher,
            )
            self.assertEqual(r_a[0]["tenant"], "sales")
            # Switching scope must NOT return sales's cached releases
            r_b = factory.load_releases_cached(
                workspace_url="https://ws.local", scope=scope_b, token="t" * 40,
                cache_file=cache, refresh_sec=60, now_fn=lambda: 105.0, fetcher=fetcher,
            )
            self.assertEqual(r_b[0]["tenant"], "finance")
            self.assertEqual(calls, [("sales", ""), ("finance", "")])

            # _read_service_jwt tolerates CRLF line endings
            rdir = Path(tmp) / "runner"
            rdir.mkdir()
            (rdir / "tenant").write_bytes(b"sales\r\n")
            (rdir / "principal-id").write_bytes(b"sp-1\r\n")
            (rdir / "client-id").write_bytes(b"svc-sales-etl\r\n")
            (rdir / "token").write_bytes((self._make_fake_jwt("svc-sales-etl") + "\r\n").encode("ascii"))
            self.assertEqual(factory._read_service_jwt(sample_release(), rdir), self._make_fake_jwt("svc-sales-etl"))

    def _make_fake_jwt(self, sub: str = "svc-sales-etl") -> str:
        import base64

        def b64(obj):
            return base64.urlsafe_b64encode(json.dumps(obj).encode("utf-8")).decode("ascii").rstrip("=")

        return f"{b64({'alg': 'RS256'})}.{b64({'iss': 'uqp-console', 'workload': 'ETL', 'aud': 'uqp-gateway', 'sub': sub})}.sig"

    def test_execute_trino_sql_enforces_https_nexturi_503_retry_and_timeout_cancel(self):
        import time as _time
        from unittest import mock

        rel = sample_release()
        task = rel["tasks"][0]
        jwt = self._make_fake_jwt()

        # 1. Plaintext HTTP rejected by default
        with mock.patch.object(factory, "_read_service_jwt", return_value=jwt), \
                mock.patch.dict(os.environ, {"UQP_GATEWAY_ANALYTIC_URL": "http://127.0.0.1:8080"}, clear=False):
            os.environ.pop("UQP_ALLOW_INSECURE_GATEWAY_HTTP", None)
            with self.assertRaises(ValueError):
                factory.execute_trino_sql(task, "SELECT 1", rel, deadline=_time.monotonic() + 10)

        # 2. 503 retry succeeds + 3. Cross-origin nextUri rejected + 4. Timeout sends DELETE cancel
        state = {"mode": "retry_503", "calls": 0, "deletes": []}

        class TrinoStub(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                state["calls"] += 1
                if state["mode"] == "retry_503" and state["calls"] == 1:
                    self.send_response(503)
                    self.end_headers()
                    return
                port = self.server.server_address[1]
                if state["mode"] == "bad_origin":
                    body = {"id": "q1", "nextUri": "http://evil.example:9999/v1/statement/q1/2"}
                elif state["mode"] == "timeout_cancel":
                    body = {"id": "q_timeout", "nextUri": f"http://127.0.0.1:{port}/v1/statement/q_timeout/2"}
                else:
                    body = {"id": "q_ok", "data": [[1], [2]], "nextUri": f"http://127.0.0.1:{port}/v1/statement/q_ok/2"}
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(body).encode("utf-8"))

            def do_GET(self):
                if state["mode"] == "timeout_cancel":
                    _time.sleep(0.35)
                    body = {"id": "q_timeout", "data": []}
                elif state["mode"] == "id_changed":
                    body = {"id": "q_other", "data": []}
                else:
                    body = {"id": "q_ok", "data": [[3]]}
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(body).encode("utf-8"))

            def do_DELETE(self):
                state["deletes"].append(self.path)
                self.send_response(204)
                self.end_headers()

            def log_message(self, *args):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), TrinoStub)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = f"http://127.0.0.1:{srv.server_address[1]}"
            env = {"UQP_GATEWAY_ANALYTIC_URL": url, "UQP_ALLOW_INSECURE_GATEWAY_HTTP": "true"}
            with mock.patch.object(factory, "_read_service_jwt", return_value=jwt), mock.patch.dict(os.environ, env, clear=False):
                # 503 retry succeeds
                res = factory.execute_trino_sql(task, "SELECT 1", rel, deadline=_time.monotonic() + 10)
                self.assertEqual(res["queryId"], "q_ok")
                self.assertEqual(res["rows"], 3)

                # Cross-origin nextUri rejected
                state["mode"] = "bad_origin"
                with self.assertRaises(RuntimeError):
                    factory.execute_trino_sql(task, "SELECT 1", rel, deadline=_time.monotonic() + 10)

                # Changed queryId rejected
                state["mode"] = "id_changed"
                with self.assertRaises(RuntimeError):
                    factory.execute_trino_sql(task, "SELECT 1", rel, deadline=_time.monotonic() + 10)

                # Timeout triggers DELETE cancel on active nextUri
                state["mode"] = "timeout_cancel"
                state["deletes"].clear()
                with self.assertRaises(TimeoutError):
                    factory.execute_trino_sql(task, "SELECT 1", rel, deadline=_time.monotonic() + 0.08)
                self.assertIn("/v1/statement/q_timeout/2", state["deletes"])
        finally:
            srv.shutdown()
            srv.server_close()

    def test_uqp_quality_honors_custom_ca_cert_env(self):
        from unittest import mock
        import uqp_quality

        with mock.patch.dict(os.environ, {"UQP_CA_CERT_FILE": "/etc/uqp/ca.crt"}, clear=False), \
                mock.patch("ssl.create_default_context") as ctx_mock, \
                mock.patch("uqp_quality.HTTPSConnection") as conn_mock:
            conn = conn_mock.return_value
            resp = mock.MagicMock(status=200)
            resp.read.return_value = b'{"ok":true}'
            conn.getresponse.return_value = resp
            from urllib.parse import urlsplit
            out = uqp_quality._post(urlsplit("https://ws.corp.local"), "t" * 40, "resolve", {"k": "v"})
            self.assertEqual(out, {"ok": True})
            ctx_mock.assert_called_once_with(cafile="/etc/uqp/ca.crt")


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

    def test_airflow3_runtime_task_instance_hook_signatures_and_tenant_tag_isolation(self):
        import inspect

        # Airflow 3 Task SDK removed `session` parameter from task_instance listener hooks
        for method_name in ("on_task_instance_running", "on_task_instance_success", "on_task_instance_failed"):
            sig = inspect.signature(getattr(listener.UqpAirflowListener, method_name))
            self.assertNotIn("session", sig.parameters)

        scope = {"tenant": "sales", "servicePrincipalClientId": "svc-sales-etl"}
        # RuntimeTaskInstance lacks dag_run/duration but exposes task.dag.tags and start/end datetimes
        runtime_ti = SimpleNamespace(
            dag_id="uqp_" + "c" * 32,
            run_id="uqp_run-1",
            task_id="node_extract",
            try_number=2,
            start_date=datetime(2026, 12, 10, 1, 0, 0, tzinfo=timezone.utc),
            end_date=datetime(2026, 12, 10, 1, 0, 42, tzinfo=timezone.utc),
            task=SimpleNamespace(dag=SimpleNamespace(tags=["uqp", "uqp-tenant:sales"])),
        )
        ti_ev = listener.build_task_instance_event(runtime_ti, "success", scope)
        self.assertIsNotNone(ti_ev)
        self.assertEqual(ti_ev["durationSec"], 42.0)
        self.assertEqual(ti_ev["tryNumber"], 2)

        # Cross-tenant uqp-tenant tag must be suppressed even on uqp_* DAG
        other_tenant_run = SimpleNamespace(
            dag_id="uqp_" + "d" * 32,
            run_id="scheduled__2026-12-10T00:00:00+00:00",
            run_type="scheduled",
            logical_date=None,
            data_interval_end=None,
            start_date=None,
            end_date=None,
            dag=SimpleNamespace(tags=["uqp", "uqp-tenant:finance"]),
        )
        self.assertIsNone(listener.build_dag_run_event(other_tenant_run, "success", scope))


if __name__ == "__main__":
    unittest.main()
