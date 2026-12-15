"""Exercise local acceptance criteria without starting Kubernetes or Airflow."""
import importlib.util
import json
import unittest
from pathlib import Path
from unittest.mock import call, patch


spec = importlib.util.spec_from_file_location("verify_all_e2e", Path(__file__).resolve().parents[1] / "verify-all-e2e.py")
e2e = importlib.util.module_from_spec(spec)
spec.loader.exec_module(e2e)


def response(http_status, **payload):
    return e2e.Resp(http_status, json.dumps(payload), {})


class LocalAcceptanceTest(unittest.TestCase):
    def test_draft_is_refused_before_a_run_exists(self):
        url = f"{e2e.WORKSPACE}/ws/api/v1/jobs/job-1"
        replies = [response(403, code="ETL_APPROVAL_REQUIRED"), response(200, runs=[])]
        with patch.object(e2e, "http_req", side_effect=replies) as request:
            e2e._check_draft_run("session", "job-1")
        self.assertEqual(request.call_args_list, [
            call(url + "/run", method="POST", headers=e2e._ws_headers("session", True, True), body="{}"),
            call(url + "/runs", headers={"Cookie": "session"}),
        ])

    def test_wrong_refusal_success_or_nonempty_history_fails(self):
        blocked = response(403, code="ETL_APPROVAL_REQUIRED")
        for replies in ([response(200, status="SUCCEEDED", taskResults=[{}, {}])], [response(403, code="JOB_FORBIDDEN")],
                        [response(400, code="ETL_APPROVAL_REQUIRED")], [blocked, response(200, runs=[{"id": "run-1"}])],
                        [blocked, response(200)], [blocked, response(403, runs=[])]):
            with self.subTest(replies=replies), patch.object(e2e, "http_req", side_effect=replies):
                with self.assertRaises(e2e.CheckFailed):
                    e2e._check_draft_run("session", "job-1")

    def test_adapter_audit_topic_is_only_required_for_retired_deployments(self):
        def topic(name):
            return f"Topic: uqp-audit-{name} PartitionCount: 3 Configs: max.message.bytes=5242880,retention.ms=604800000\n"

        current = topic("gateway") + topic("trino")
        with patch.dict(e2e.FLAGS, clear=True):
            e2e._check_audit_topics(current)
            with self.assertRaisesRegex(e2e.CheckFailed, "uqp-audit-trino"):
                e2e._check_audit_topics(topic("gateway") + topic("adapter"))
            e2e.FLAGS["include_retired"] = True
            with self.assertRaisesRegex(e2e.CheckFailed, "uqp-audit-adapter"):
                e2e._check_audit_topics(current)
            e2e._check_audit_topics(current + topic("adapter"))
