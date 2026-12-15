"""Offline Airflow worker checks. Neither a real scheduler nor a live enterprise connection is used."""
from hashlib import sha256
import json
import ssl
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from uqp_repair import repair_decision


class AirflowFailException(Exception):
    pass


class RepairTests(unittest.TestCase):
    def setUp(self):
        self.request = dict(tenant="terminal", jobId="job-123456789abc", approvalId="apr-123456789abc",
                            payloadSha256="b3" * 32, servicePrincipalClientId="etl.batch", taskKey="daily",
                            sourceRunId="uqp_run-fix-0123456789ab", businessDate="2026-12-01")
        self.binding = SimpleNamespace(login="etl.batch", extra_dejson={"tenant": "terminal"}, schema="https",
                                       host="workspace.internal", port=9443, password="local_test_only_" * 3)
        self.get = Mock(return_value=self.binding)
        self.enterContext(patch.dict(sys.modules, {
            "airflow.sdk": SimpleNamespace(Connection=SimpleNamespace(get=self.get)),
            "airflow.exceptions": SimpleNamespace(AirflowFailException=AirflowFailException)
        }))
        self.enterContext(patch("uqp_quality.sleep"))
        self.connect = self.enterContext(patch("uqp_quality.HTTPSConnection"))
        self.http = self.connect.return_value
        self.body = dict(action="EXECUTE", taskKey="daily", sourceRunId=self.request["sourceRunId"])

    def reply(self, status, body):
        return SimpleNamespace(status=status, read=lambda limit: json.dumps(body).encode())

    def test_only_bound_decisions_can_control_the_node(self):
        for action, date in (("EXECUTE", "2026-12-01"), ("INHERIT", ""), ("EXCLUDE", "")):
            self.http.getresponse.return_value = self.reply(200, dict(self.body, action=action))
            request = dict(self.request, businessDate=date)
            self.assertEqual(repair_decision(request), action)
            expected = sha256(b'["terminal","etl.batch"]').hexdigest()[:32]
            self.get.assert_called_with("uqp_repair_" + expected)
            self.assertEqual(self.connect.call_args.args, ("workspace.internal", 9443))
            tls = self.connect.call_args.kwargs["context"]
            self.assertEqual(tls.verify_mode, ssl.CERT_REQUIRED)
            self.assertTrue(tls.check_hostname)
            method, path, body, headers = self.http.request.call_args.args
            self.assertEqual((method, path), ("POST", "/ws/api/v1/internal/etl/repair/decision"))
            self.assertEqual(json.loads(body), request)
            self.assertEqual(headers["Authorization"], "Bearer " + self.binding.password)
            self.assertNotIn(self.binding.password.encode(), body)

    def test_invalid_dates_scope_and_non_repair_requests_never_read_the_secret(self):
        for change in (dict(businessDate=None), dict(businessDate="2025-02-29"), dict(businessDate="20261201"),
                       dict(businessDate="1899-12-31"), dict(sourceRunId="uqp_run-0123456789ab"),
                       dict(sourceRunId="uqp_run-fix-0123456789AB"), dict(taskKey="daily/other"),
                       dict(payloadSha256="stale"), dict(effectiveKeys=["daily"]), dict(token="untrusted"),
                       dict(workspaceUrl="https://untrusted.invalid")):
            with self.assertRaises(AirflowFailException):
                repair_decision(dict(self.request, **change))
        self.get.assert_not_called()
        self.connect.assert_not_called()

    def test_rejects_wrong_worker_credential_or_endpoint(self):
        for change in (dict(login="other"), dict(extra_dejson={"tenant": "other"}), dict(schema="http"),
                       dict(host="user@workspace.internal"), dict(host="workspace.internal/path"),
                       dict(port=0), dict(password="short")):
            self.get.return_value = SimpleNamespace(**{**vars(self.binding), **change})
            with self.assertRaises(AirflowFailException):
                repair_decision(self.request)
        self.connect.assert_not_called()

    def test_never_follows_redirects_or_accepts_a_decision_for_another_run_or_node(self):
        for status, body in ((307, self.body), (403, self.body), (409, {"code": "REPAIR_NOT_ALLOWED"}),
                             (200, dict(self.body, action="SKIP")), (200, dict(self.body, sourceRunId="wrong")),
                             (200, dict(self.body, taskKey="other")), (200, dict(self.body, sql="SELECT *"))):
            self.http.getresponse.return_value = self.reply(status, body)
            with self.assertRaises(AirflowFailException):
                repair_decision(self.request)
        self.assertEqual(self.connect.call_count, 7)

    def test_short_retries_reuse_identical_bindings_and_exhaustion_stops_dispatch(self):
        self.http.getresponse.side_effect = [self.reply(503, {}), self.reply(200, self.body)]
        self.assertEqual(repair_decision(self.request), "EXECUTE")
        self.http.getresponse.side_effect = TimeoutError(self.binding.password)
        with self.assertRaises(RuntimeError) as failure:
            repair_decision(self.request)
        self.assertNotIn(self.binding.password, str(failure.exception))
        self.assertEqual(self.http.request.call_args_list, [self.http.request.call_args] * 5)
