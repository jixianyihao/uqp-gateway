"""Check the local DAG's treatment of the Trino table authorization result without a live scheduler."""
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import yaml


class WorkspaceRunnerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = Path(__file__).resolve().parents[2] / "infra/11-airflow.yaml"
        code = next(yaml.safe_load_all(path.read_text(encoding="utf-8")))["data"]["uqp_workspace_runner.py"]
        compile(code, "uqp_workspace_runner.py", "exec")
        # Load the deployed task helpers without importing the optional Airflow package or constructing a DAG.
        helpers = code[code.index("def validate_and_log"):code.index("with DAG(")]
        scope = {}
        exec("import os, json, ssl, urllib.request\n" + helpers, scope)
        cls.execute = staticmethod(scope["execute_uqp_workload"])

    def run_task(self, bearer="fixture"):
        task = {"sql": "SELECT * FROM sales.daily.orders", "cid": "10", "readOnly": True}
        with redirect_stdout(io.StringIO()):
            return self.execute(dag_run=SimpleNamespace(conf={"tasks": [task], "bearerToken": bearer}))

    @patch.dict(os.environ, {"UQP_CA_CERT_FILE": "/fixture/ca.crt"})
    @patch("urllib.request.urlopen")
    def test_initial_page_denial_is_a_failure(self, send):
        send.return_value = io.BytesIO(json.dumps({"error": {"message": "private detail"}}).encode())
        with self.assertRaises(RuntimeError) as error:
            self.run_task()
        self.assertNotIn("private detail", str(error.exception))
        headers = {k.lower(): v for k, v in send.call_args.args[0].header_items()}
        self.assertEqual(headers["x-uqp-data-source"], "10")
        self.assertEqual(headers["x-uqp-read-only"], "true")
        self.assertNotIn("x-trino-catalog", headers)

    @patch("urllib.request.urlopen")
    def test_spark_callback_uses_the_workspace_session(self, send):
        send.return_value = io.BytesIO(b'{"rowCount":1}')
        conf = {"engine": "SPARK", "sessionCookie": "fixture", "workspaceUrl": "https://workspace.example",
                "tasks": [{"sql": "SELECT 1"}]}
        with redirect_stdout(io.StringIO()):
            self.execute(dag_run=SimpleNamespace(conf=conf))
        request = send.call_args.args[0]
        self.assertEqual(request.full_url, "https://workspace.example/ws/api/v1/spark/execute")
        self.assertEqual(request.get_header("Cookie"), "uqp_workspace_session=fixture")
        self.assertEqual(request.get_header("Origin"), "https://workspace.example")

    @patch("urllib.request.urlopen")
    def test_missing_credentials_never_simulate_success(self, send):
        with self.assertRaises(RuntimeError):
            self.run_task(bearer="")
        send.assert_not_called()

    @patch("urllib.request.urlopen")
    def test_success_is_still_reported(self, send):
        send.return_value = io.BytesIO(b'{"data":[[1]]}')
        self.assertEqual(self.run_task()[0]["status"], "SUCCEEDED")
