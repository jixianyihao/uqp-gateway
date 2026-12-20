"""Offline contracts for scheduled parent notifications. No live Airflow or HTTP service."""
from dataclasses import replace
from hashlib import sha256
import json
import ssl
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from uqp_quality import QualityRejected
from uqp_schedule import ScheduledRunNotifier


SOURCE = "scheduled__2026-12-13T02:00:00+08:00"
DAG = "uqp_" + sha256(b"terminal/job-123456789abc").hexdigest()[:32]
RUN = "run-" + sha256(f'["terminal","job-123456789abc","{SOURCE}"]'.encode()).hexdigest()[:36]


class ParentRun:
    dag_id, run_id, run_type = DAG, SOURCE, SimpleNamespace(value="scheduled")

    @property
    def conf(self):
        raise AssertionError("DagRun conf must not participate in this protocol")


class ScheduledRunTests(unittest.TestCase):
    def setUp(self):
        self.secret = Mock(return_value="test_only_" * 4)
        self.notifier = ScheduledRunNotifier("https://workspace.internal:9443", "terminal", "etl.batch",
                                             "job-123456789abc", "apr-123456789abc", "bf" * 32, self.secret)
        self.enterContext(patch("uqp_quality.sleep"))
        self.connect = self.enterContext(patch("uqp_quality.HTTPSConnection"))
        self.http = self.connect.return_value
        self.http.getresponse.return_value = self.reply(200, {"runId": RUN})

    @staticmethod
    def reply(status, data):
        return SimpleNamespace(status=status, read=lambda limit: json.dumps(data).encode())

    def test_callbacks_and_event_bridge_send_identical_minimal_metadata(self):
        for state in ("running", "success", "failed"):
            run = ParentRun()
            run.state = state
            context = dict(dag_run=run, run_id=SOURCE, params=dict(tenant="forged", sql="untrusted"))
            self.assertEqual(self.notifier(context), RUN)
        self.assertEqual(self.notifier.notify(dag_id=DAG, source_run_id=SOURCE), RUN)
        self.assertEqual(self.connect.call_args.args, ("workspace.internal", 9443))
        tls = self.connect.call_args.kwargs["context"]
        self.assertTrue(tls.check_hostname)
        self.assertEqual(tls.verify_mode, ssl.CERT_REQUIRED)
        self.assertEqual(self.http.request.call_args_list, [self.http.request.call_args] * 4)
        method, path, body, headers = self.http.request.call_args.args
        self.assertEqual((method, path), ("POST", "/ws/api/v1/internal/etl/scheduled/runs"))
        self.assertEqual(headers["Authorization"], "Bearer " + self.secret.return_value)
        self.assertEqual(json.loads(body), dict(tenant="terminal", jobId="job-123456789abc",
                         servicePrincipalClientId="etl.batch", approvalId="apr-123456789abc",
                         payloadSha256="bf" * 32, sourceRunId=SOURCE))
        self.assertNotIn(self.secret.return_value, repr(self.notifier))

    def test_wrong_dag_manual_and_forged_events_cannot_read_credentials(self):
        for data in (dict(run_type="manual"), dict(run_id="uqp_run-123456789abc"),
                     dict(run_id="scheduled__../path"), dict(dag_id="other")):
            run = ParentRun()
            vars(run).update(data)
            with self.assertRaises(QualityRejected):
                self.notifier(dict(dag_run=run))
        with self.assertRaises(QualityRejected):
            self.notifier(dict(dag_run=ParentRun(), run_id="scheduled__other"))
        for data in (dict(payload_sha256="stale"), dict(workspace_url="http://workspace.internal"),
                     dict(workspace_url="https://user@workspace.internal"), dict(tenant="other")):
            with self.assertRaises(QualityRejected):
                replace(self.notifier, **data)(dict(dag_run=ParentRun()))
        self.secret.assert_not_called()
        self.connect.assert_not_called()

    def test_only_http_200_and_exact_run_identity_confirm_registration(self):
        for status, data in ((200, {"runId": "run-" + "f" * 36}), (200, {"runId": RUN, "sql": "extra"}),
                             (201, {"runId": RUN}), (307, {"runId": RUN}), (403, {"message": "private"})):
            self.http.getresponse.return_value = self.reply(status, data)
            with self.assertRaises(QualityRejected):
                self.notifier(dict(dag_run=ParentRun()))
        self.assertEqual(self.connect.call_count, 5)

    def test_idempotent_retries_and_no_leaks_on_failure(self):
        self.http.getresponse.side_effect = [TimeoutError(), self.reply(503, {}), self.reply(200, {"runId": RUN})]
        self.assertEqual(self.notifier(dict(dag_run=ParentRun())), RUN)
        self.assertEqual(self.http.request.call_args_list, [self.http.request.call_args] * 3)
        self.secret.side_effect = RuntimeError(self.secret.return_value)
        with self.assertRaises(RuntimeError) as error:
            self.notifier(dict(dag_run=ParentRun()))
        self.assertNotIn(self.secret.return_value, str(error.exception))
        self.assertEqual(self.connect.call_count, 3)

    def test_accepts_airflow3_asset_triggered_parent_runs(self):
        asset_source = "asset_triggered__2026-12-19T08:00:00+00:00"
        asset_run_id = "run-" + sha256(f'["terminal","job-123456789abc","{asset_source}"]'.encode()).hexdigest()[:36]
        self.http.getresponse.return_value = self.reply(200, {"runId": asset_run_id})
        run = SimpleNamespace(dag_id=DAG, run_id=asset_source, run_type=SimpleNamespace(value="asset_triggered"))
        self.assertEqual(self.notifier(dict(dag_run=run, run_id=asset_source)), asset_run_id)
        body = json.loads(self.http.request.call_args.args[2])
        self.assertEqual(body["sourceRunId"], asset_source)
