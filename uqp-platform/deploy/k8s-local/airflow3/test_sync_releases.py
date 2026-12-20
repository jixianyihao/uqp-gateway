import ast
import hashlib
import io
import json
import os
import tempfile
import unittest
from contextlib import ExitStack, redirect_stderr
from pathlib import Path
from unittest.mock import patch

import sync_releases as sync


def release(**changes):
    return {
        "tenant": "terminal", "servicePrincipalId": "sp-1", "servicePrincipalClientId": "runner-client",
        "jobId": "job-1", "approvalId": "apr-1", "payloadSha256": "a" * 64, "dagId": "uqp_workspace_runner",
        "enabled": True, "scheduleCron": "0 6 * * *", "timezone": "Asia/Shanghai", "maxRetries": 0, "timeoutSec": 180,
        "tasks": [{"taskKey": "valid", "dependsOn": [], "sql": "SELECT confidential", "businessDateOffsetDays": -4},
                  {"taskKey": "rate", "dependsOn": ["valid"], "sql": "SELECT 2", "name": "指标"}],
        **changes,
    }


class TestSyncReleases(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.snapshot = root / "hosted/releases.json"
        self.dags = root / "dags"
        self.dags.mkdir()
        self.token = "test-machine-token_0123456789abcdef"
        for name, value in (("tenant", "terminal"), ("principal-id", "sp-1"), ("client-id", "runner-client"),
                            ("token", self.token)):
            (root / name).write_text(value + "\n", encoding="ascii")
        stack.enter_context(patch.multiple(sync, RUNNER=root, TOKEN=root / "token",
                                           SNAPSHOT=self.snapshot, DAGS=self.dags))
        stack.enter_context(patch.dict(os.environ, {"UQP_CA_CERT_FILE": "/trust/ca.pem",
                                                    "UQP_WORKSPACE_URL": "https://workspace.internal:8443/"}))
        self.ca = stack.enter_context(patch.object(sync.ssl, "create_default_context"))
        self.https = stack.enter_context(patch.object(sync.http.client, "HTTPSConnection"))
        self.http = self.https.return_value
        self.response = self.http.getresponse.return_value
        self.response.status = 200
        self.script = self.dags / ("uqp_" + hashlib.sha256(b"terminal/job-1/apr-1/" + b"a" * 64).hexdigest()[:32] + ".py")

    def serve(self, *releases):
        self.response.read.return_value = json.dumps({"releases": releases}).encode()

    def test_only_machine_identity_and_minimal_ascii_dag_with_full_protected_snapshot(self):
        live = release()
        disabled = release(jobId="disabled", enabled=False)
        manual = release(jobId="manual", scheduleCron="")
        self.serve(live, disabled, manual)
        sync.sync_once()
        self.ca.assert_called_once_with(cafile="/trust/ca.pem")
        self.https.assert_called_once_with("workspace.internal", 8443, timeout=8, context=self.ca.return_value)
        args, kwargs = self.http.request.call_args
        self.assertEqual(args, ("POST", "/ws/api/v1/internal/etl/hosted/releases"))
        self.assertEqual(json.loads(kwargs["body"]), {"tenant": "terminal", "servicePrincipalClientId": "runner-client"})
        self.assertEqual(kwargs["headers"], {"Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        self.assertEqual(json.loads(self.snapshot.read_bytes()), {"releases": [live, disabled, manual]})
        if os.name == "posix":
            self.assertEqual(self.snapshot.stat().st_mode & 0o777, 0o640)
        self.assertEqual(list(self.dags.iterdir()), [self.script])
        data = self.script.read_text(encoding="ascii")
        self.assertTrue(data.startswith("# airflow DAG\nfrom hosted import scheduled_dag\ndag = scheduled_dag("))
        meta = ast.literal_eval(ast.parse(data).body[1].value.args[0])
        self.assertEqual(set(meta), {"tenant", "jobId", "approvalId", "payloadSha256", "timezone",
                                     "timeoutSec", "maxRetries", "scheduleCron", "tasks"})
        self.assertEqual(meta["tasks"], [{"taskKey": "valid", "dependsOn": []},
                                         {"taskKey": "rate", "dependsOn": ["valid"]}])
        for hidden in ["SELECT", "confidential", self.token, "runner-client", "businessDateOffsetDays"]:
            self.assertNotIn(hidden, data)
        os.utime(self.snapshot, (1, 1))
        os.utime(self.script, (1, 1))
        sync.sync_once()
        self.assertGreater(self.snapshot.stat().st_mtime, 1)
        self.assertEqual(self.script.stat().st_mtime, 1)

    def test_no_generated_python_injection_and_legacy_task_count(self):
        value = "a')\nraise Exception('泄漏')\n#"
        self.serve(release(timezone=value, tasks=[{"sql": "SELECT 1"}, {"sql": "SELECT 2"}]))
        sync.sync_once()
        tree = ast.parse(self.script.read_text(encoding="ascii"))
        self.assertEqual(len(tree.body), 2)
        meta = ast.literal_eval(tree.body[-1].value.args[0])
        self.assertEqual(meta["timezone"], value)
        self.assertEqual(meta["tasks"], [{}, {}])

    def test_only_success_can_prune_owned_files_with_exact_name_and_marker(self):
        self.serve(release())
        sync.sync_once()
        owned = self.script.read_bytes()
        keep = {"uqp_workspace_runner.py": owned, "uqp_wrong.py": owned, "uqp_" + "c" * 33 + ".py": owned,
                "uqp_" + "g" * 32 + ".py": owned, "uqp_" + "f" * 32 + ".py": b"# airflow DAG\nprint('local')\n"}
        for name, value in keep.items():
            (self.dags / name).write_bytes(value)
        self.serve()
        self.response.status = 503
        with self.assertRaises(ValueError):
            sync.sync_once()
        self.assertEqual(self.script.read_bytes(), owned)
        self.response.status = 200
        sync.sync_once()
        self.assertEqual(json.loads(self.snapshot.read_bytes()), {"releases": []})
        self.assertEqual({path.name: path.read_bytes() for path in self.dags.iterdir()}, keep)
        self.script.write_bytes(b"# local DAG")
        self.serve(release())
        with self.assertRaises(ValueError):
            sync.sync_once()
        self.assertEqual(self.script.read_bytes(), b"# local DAG")
        self.assertEqual(json.loads(self.snapshot.read_bytes()), {"releases": []})

    def test_reject_invalid_or_mixed_snapshot_before_writing_anything(self):
        self.serve(release())
        sync.sync_once()
        prior = self.snapshot.read_bytes()
        os.utime(self.snapshot, (1, 1))
        for change in ({"tenant": "other"}, {"servicePrincipalId": "foreign"}, {"servicePrincipalClientId": "foreign"},
                       {"dagId": "unrelated"},
                       {"jobId": "job-2"}, {"enabled": 1}, {"tasks": [{"taskKey": "t", "dependsOn": ["t"]}]},
                       {"tasks": [{"taskKey": "t", "dependsOn": ["missing"]}]}, {"payloadSha256": "bad"}):
            self.serve(release(jobId="job-2"), release(**change))
            with self.subTest(change=change), self.assertRaises(ValueError):
                sync.sync_once()
        for body in [b'{"releases":[],"releases":[]}', b'{"releases":[],"next":"page"}', b'{"releases":{}', b'{}']:
            self.response.read.return_value = body
            with self.assertRaises(ValueError):
                sync.sync_once()
        self.assertEqual(self.snapshot.read_bytes(), prior)
        self.assertEqual(self.snapshot.stat().st_mtime, 1)
        self.assertEqual(list(self.dags.iterdir()), [self.script])

    def test_failure_never_logs_credentials_or_payload_and_retries(self):
        failure = ValueError(self.token + " SELECT confidential")
        errors = io.StringIO()
        with patch.object(sync, "sync_once", side_effect=[failure, KeyboardInterrupt()]) as attempt, \
                patch.object(sync.time, "sleep") as sleep, redirect_stderr(errors), self.assertRaises(KeyboardInterrupt):
            sync.main()
        self.assertEqual(attempt.call_count, 2)
        sleep.assert_called_once()
        self.assertTrue(errors.getvalue())
        self.assertNotIn(self.token, errors.getvalue())
        self.assertNotIn("confidential", errors.getvalue())

    def test_no_redirect_or_insecure_endpoint(self):
        self.response.status = 307
        with self.assertRaises(ValueError):
            sync.sync_once()
        self.http.request.assert_called_once()
        self.http.close.assert_called_once()
        self.response.read.assert_not_called()
        for url in ("http://workspace.internal", "https://other@workspace.internal", "https://workspace.internal/?x=1"):
            with patch.dict(os.environ, {"UQP_WORKSPACE_URL": url}), self.assertRaises(ValueError):
                sync.sync_once()
        self.http.request.assert_called_once()

    def test_propagates_custom_concurrency_and_validates_parameters_without_leaking_values(self):
        custom = release(maxConcurrentRuns=4, parameters={"region": "cn-east-secret", "limit": "50"})
        self.serve(custom)
        sync.sync_once()
        data = self.script.read_text(encoding="ascii")
        meta = ast.literal_eval(ast.parse(data).body[1].value.args[0])
        self.assertEqual(meta["maxConcurrentRuns"], 4)
        self.assertNotIn("cn-east-secret", data)
        self.assertNotIn("parameters", meta)
        for bad in ({"maxConcurrentRuns": 0}, {"maxConcurrentRuns": 21}, {"maxConcurrentRuns": True},
                    {"parameters": {"token": "abc"}}, {"parameters": {"region": "{{ ds }}"}},
                    {"parameters": {"bad-key": "ok"}}):
            self.serve(release(**bad))
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                sync.sync_once()

    def test_generates_hosted_dag_for_pure_asset_trigger_and_rejects_self_loop(self):
        asset_rel = release(scheduleCron="", triggerConfig={
            "type": "TABLE_UPDATE",
            "assetInputs": ["iceberg.ods.orders", "iceberg.ods.customers"],
            "assetLogic": "ALL",
            "assetOutputs": ["iceberg.dwd.order_fact"],
        })
        self.serve(asset_rel)
        sync.sync_once()
        data = self.script.read_text(encoding="ascii")
        meta = ast.literal_eval(ast.parse(data).body[1].value.args[0])
        self.assertEqual(meta["assetInputUris"], [
            "uqp://terminal/table/iceberg.ods.orders",
            "uqp://terminal/table/iceberg.ods.customers",
        ])
        self.assertEqual(meta["assetLogic"], "ALL")
        self.assertEqual(meta["assetOutputUris"], ["uqp://terminal/table/iceberg.dwd.order_fact"])
        for bad_tc in (
            {"assetInputs": ["iceberg.ods.orders"], "assetOutputs": ["iceberg.ods.orders"]},
            {"assetInputs": ["bad;table"], "assetLogic": "ALL"},
            {"assetInputs": ["iceberg.ods.orders"], "assetLogic": "XOR"},
        ):
            self.serve(release(scheduleCron="", triggerConfig=bad_tc))
            with self.subTest(bad_tc=bad_tc), self.assertRaises(ValueError):
                sync.sync_once()


if __name__ == "__main__":
    unittest.main()
